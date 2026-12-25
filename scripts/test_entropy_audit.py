#!/usr/bin/env python3
"""Unit tests for scripts/entropy_audit.py (stdlib unittest)."""

from __future__ import annotations

import pathlib
import sys
import tempfile
import unittest

SCRIPT_DIR = pathlib.Path(__file__).resolve().parent
REPO_ROOT = SCRIPT_DIR.parent
sys.path.insert(0, str(SCRIPT_DIR))

import entropy_audit  # noqa: E402


class TestEntropyAudit(unittest.TestCase):
    def test_live_repository_passes_audit(self) -> None:
        errors = entropy_audit.run_audit(REPO_ROOT)
        self.assertEqual(errors, [])

    def test_detects_missing_manifest_path_and_bad_skill_frontmatter(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            root = pathlib.Path(tmp)
            (root / "AGENTS.md").write_text("# AGENTS\n" * 205, encoding="utf-8")
            (root / "docs" / "ddd").mkdir(parents=True)
            (root / "docs" / "manifest.yaml").write_text(
                "core_docs:\n  missing: docs/does_not_exist.md\n",
                encoding="utf-8",
            )
            skill_dir = root / ".agents" / "skills" / "broken"
            skill_dir.mkdir(parents=True)
            (skill_dir / "SKILL.md").write_text("# no frontmatter\n", encoding="utf-8")

            errors = entropy_audit.run_audit(root)
            self.assertTrue(any("AGENTS.md exceeds" in e for e in errors))
            self.assertTrue(any("does_not_exist.md" in e for e in errors))
            self.assertTrue(any("frontmatter" in e for e in errors))
            self.assertTrue(any("Missing required DDD doc" in e for e in errors))


if __name__ == "__main__":
    unittest.main()
