#!/usr/bin/env python3
"""Offline unit tests for the periodic English lexicon pipeline."""

import contextlib
import gzip
import hashlib
import io
import json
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
import package_lexicon_release as packager  # noqa: E402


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

    def test_release_tag_and_snapshot_tag_validation(self):
        self.assertEqual(packager.validate_release_tag("lexicon-latest"), "lexicon-latest")
        self.assertEqual(packager.validate_release_tag("lexicon-2026.12"), "lexicon-2026.12")
        self.assertEqual(packager.validate_release_tag("lexicon-2026.12-r1"), "lexicon-2026.12-r1")

        self.assertEqual(packager.validate_snapshot_tag("lexicon-2026.12"), "lexicon-2026.12")
        self.assertEqual(packager.validate_snapshot_tag("lexicon-2026.12-r1"), "lexicon-2026.12-r1")
        self.assertEqual(packager.extract_version_from_snapshot_tag("lexicon-2026.12"), "2026.12")

        with self.assertRaises(ValueError):
            packager.validate_snapshot_tag("lexicon-latest")

        for invalid in ("v1.0.1", "main-head", "latest", "lexicon-2026", "../escape", "lexicon-2026.12/../bad", ""):
            with self.assertRaises(ValueError, msg=f"Expected rejection for release tag {invalid!r}"):
                packager.validate_release_tag(invalid)
            with self.assertRaises(ValueError, msg=f"Expected rejection for snapshot tag {invalid!r}"):
                packager.validate_snapshot_tag(invalid)

    def test_package_release_generates_deterministic_assets_checksums_and_metadata(self):
        with tempfile.TemporaryDirectory() as tmp:
            case_path = os.path.join(tmp, "english_case_lexicon.tsv")
            lower_path = os.path.join(tmp, "english_lower_vocab.txt")
            spell_path = os.path.join(tmp, "vocab.txt")
            audit_path = os.path.join(tmp, "audit.md")
            out_dir = os.path.join(tmp, "release_out")

            case_content = "tailscale\t6.500\tTailscale:1.0000\nkubernetes\t7.200\tKubernetes:1.0000\n"
            lower_content = "the\t10.000\ntail\t7.100\nan\t9.500\n"
            spell_content = "the\nTailscale\nKubernetes\ntail\n"
            audit_content = "## Periodic English Lexicon Diff & Safety Audit\n- Added: +2\n"

            with open(case_path, "w", encoding="utf-8") as f:
                f.write(case_content)
            with open(lower_path, "w", encoding="utf-8") as f:
                f.write(lower_content)
            with open(spell_path, "w", encoding="utf-8") as f:
                f.write(spell_content)
            with open(audit_path, "w", encoding="utf-8") as f:
                f.write(audit_content)

            metadata = packager.package_release(
                tag="lexicon-latest",
                snapshot_tag="lexicon-2026.12",
                out_dir=out_dir,
                repo="kenichikurihara/jotinput",
                git_sha="abcdef1234567890",
                run_id=987654,
                case_lexicon_path=case_path,
                lower_vocab_path=lower_path,
                spelling_vocab_path=spell_path,
                audit_report_path=audit_path,
                published_at_ms=1765315200000,
            )

            expected_files = [
                "english_case_lexicon.tsv",
                "english_case_lexicon.tsv.gz",
                "english_lower_vocab.txt",
                "english_lower_vocab.txt.gz",
                "english_spelling_vocab.txt",
                "english_spelling_vocab.txt.gz",
                "LICENSE_LEXICON.txt",
                "SHA256SUMS.txt",
                "lexicon-metadata.json",
                "RELEASE_NOTES.md",
            ]
            actual_files = sorted(os.listdir(out_dir))
            self.assertEqual(actual_files, sorted(expected_files))

            for raw_name in ("english_case_lexicon.tsv", "english_lower_vocab.txt", "english_spelling_vocab.txt"):
                with open(os.path.join(out_dir, raw_name), "rb") as f_raw:
                    raw_bytes = f_raw.read()
                with gzip.open(os.path.join(out_dir, f"{raw_name}.gz"), "rb") as f_gz:
                    self.assertEqual(f_gz.read(), raw_bytes)

            with open(os.path.join(out_dir, "SHA256SUMS.txt"), "r", encoding="utf-8") as f_sums:
                sum_lines = [line.strip() for line in f_sums if line.strip()]
            self.assertEqual(len(sum_lines), 7)
            parsed_sums = {}
            for line in sum_lines:
                digest, fname = line.split("  ", 1)
                with open(os.path.join(out_dir, fname), "rb") as f_target:
                    actual_digest = hashlib.sha256(f_target.read()).hexdigest()
                self.assertEqual(digest, actual_digest)
                parsed_sums[fname] = digest

            with open(os.path.join(out_dir, "lexicon-metadata.json"), "r", encoding="utf-8") as f_meta:
                loaded_meta = json.load(f_meta)
            self.assertEqual(loaded_meta, metadata)
            self.assertEqual(loaded_meta["schemaVersion"], 1)
            self.assertEqual(loaded_meta["tag"], "lexicon-latest")
            self.assertEqual(loaded_meta["snapshotTag"], "lexicon-2026.12")
            self.assertEqual(loaded_meta["version"], "2026.12")
            self.assertEqual(loaded_meta["gitSha"], "abcdef1234567890")
            self.assertEqual(loaded_meta["runId"], 987654)

            expected_counts = {
                "caseLexicon": 2,
                "caseLexiconGz": 2,
                "lowerVocab": 3,
                "lowerVocabGz": 3,
                "spellingVocab": 4,
                "spellingVocabGz": 4,
            }
            for asset_key, asset_info in loaded_meta["assets"].items():
                fname = asset_info["name"]
                self.assertEqual(
                    asset_info["downloadUrl"],
                    f"https://github.com/kenichikurihara/jotinput/releases/download/lexicon-latest/{fname}",
                )
                self.assertEqual(asset_info["sha256"], parsed_sums[fname])
                self.assertEqual(asset_info["sizeBytes"], os.path.getsize(os.path.join(out_dir, fname)))
                if asset_key in expected_counts:
                    self.assertEqual(asset_info["entryCount"], expected_counts[asset_key])

            with open(os.path.join(out_dir, "RELEASE_NOTES.md"), "r", encoding="utf-8") as f_notes:
                notes = f_notes.read()
            self.assertIn("lexicon-latest", notes)
            self.assertIn("lexicon-2026.12", notes)
            self.assertIn("--prerelease --latest=false", notes)
            self.assertIn("/releases/latest", notes)
            self.assertIn("## Periodic English Lexicon Diff & Safety Audit", notes)

    def test_compare_english_release_content_and_cli_mode(self):
        base_meta = {
            "schemaVersion": 1,
            "tag": "lexicon-latest",
            "snapshotTag": "lexicon-2026.12",
            "version": "2026.12",
            "gitSha": "1111111",
            "publishedAtMs": 1000,
            "runId": 10,
            "assets": {
                "caseLexicon": {"name": "english_case_lexicon.tsv", "sha256": "aaaa"},
                "lowerVocab": {"name": "english_lower_vocab.txt", "sha256": "bbbb"},
                "spellingVocab": {"name": "english_spelling_vocab.txt", "sha256": "cccc"},
                "license": {"name": "LICENSE_LEXICON.txt", "sha256": "dddd"},
            },
        }

        # 1. Unpublished -> changed=True
        unpub = packager.compare_english_release_content(base_meta, None)
        self.assertTrue(unpub["changed"])
        self.assertEqual(unpub["reason"], "not_yet_published")
        self.assertEqual(unpub["changedAssets"], ["caseLexicon", "lowerVocab", "spellingVocab"])

        # 2. Only volatile metadata + license hash differ -> changed=False
        same_content = json.loads(json.dumps(base_meta))
        same_content["snapshotTag"] = "lexicon-2027.01"
        same_content["version"] = "2027.01"
        same_content["gitSha"] = "2222222"
        same_content["publishedAtMs"] = 9999
        same_content["runId"] = 20
        same_content["assets"]["license"]["sha256"] = "eeee"
        same_res = packager.compare_english_release_content(same_content, base_meta)
        self.assertFalse(same_res["changed"])
        self.assertEqual(same_res["reason"], "up_to_date")
        self.assertEqual(same_res["changedAssets"], [])
        self.assertEqual(same_res["publishedTag"], "lexicon-2026.12")

        # 3. Changed caseLexicon / lowerVocab / spellingVocab -> changed=True
        for key in ("caseLexicon", "lowerVocab", "spellingVocab"):
            modified = json.loads(json.dumps(base_meta))
            modified["assets"][key]["sha256"] = "ffff"
            res = packager.compare_english_release_content(modified, base_meta)
            self.assertTrue(res["changed"])
            self.assertEqual(res["reason"], "content_changed")
            self.assertEqual(res["changedAssets"], [key])

        # 4. CLI --check-diff-against-latest mode (unchanged + --fail-on-error)
        with tempfile.TemporaryDirectory() as tmp:
            meta_path = os.path.join(tmp, "lexicon-metadata.json")
            with open(meta_path, "w", encoding="utf-8") as f:
                json.dump(same_content, f)

            buf = io.StringIO()
            with (
                mock.patch.object(packager, "fetch_published_english_metadata", return_value=(base_meta, None)),
                mock.patch.object(sys, "argv", [
                    "package_lexicon_release.py",
                    "--check-diff-against-latest",
                    "--metadata-path", meta_path,
                    "--fail-on-error",
                ]),
                contextlib.redirect_stdout(buf),
            ):
                packager.main()
            parsed = json.loads(buf.getvalue())
            self.assertFalse(parsed["changed"])
            self.assertEqual(parsed["reason"], "up_to_date")

            buf_err = io.StringIO()
            with (
                mock.patch.object(packager, "fetch_published_english_metadata", return_value=(None, "HTTP 502")),
                mock.patch.object(sys, "argv", [
                    "package_lexicon_release.py",
                    "--check-diff-against-latest",
                    "--metadata-path", meta_path,
                    "--fail-on-error",
                ]),
                contextlib.redirect_stdout(buf_err),
            ):
                with self.assertRaises(SystemExit) as ctx_err:
                    packager.main()
            self.assertEqual(ctx_err.exception.code, 1)
            self.assertEqual(json.loads(buf_err.getvalue())["reason"], "metadata_fetch_error")


if __name__ == "__main__":
    unittest.main()
