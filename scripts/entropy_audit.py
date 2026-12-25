#!/usr/bin/env python3
"""Repository entropy auditor for JotInput (stdlib-only).

Checks:
  1. AGENTS.md stays concise (<= 200 lines).
  2. Every file/directory path referenced in docs/manifest.yaml exists on disk.
  3. Every .agents/skills/*/SKILL.md has YAML frontmatter with name and description.
  4. Core docs/ddd/ architecture documents exist.
  5. Prints top-10 largest Kotlin/C++ production source files (informational).
"""

from __future__ import annotations

import pathlib
import re

REPO_ROOT = pathlib.Path(__file__).resolve().parent.parent
MAX_AGENTS_LINES = 200
REQUIRED_DDD_DOCS = (
    "docs/ddd/README.md",
    "docs/ddd/context_map.md",
    "docs/ddd/dmn_decision_models.md",
    "docs/ddd/alloy_formal_verification.md",
)
MANIFEST_PATH_RE = re.compile(
    r"^\s*(?:-\s+|[a-z_]+:\s+)((?:app|core-shared|docs|tools|eval|AGENTS\.md)[^\s#]*)",
    re.MULTILINE,
)


def parse_frontmatter(text: str) -> dict[str, str]:
    lines = text.splitlines()
    if not lines or lines[0].strip() != "---":
        return {}
    data: dict[str, str] = {}
    for line in lines[1:]:
        if line.strip() == "---":
            return data
        if ":" in line:
            key, val = line.split(":", 1)
            data[key.strip()] = val.strip()
    return {}


def collect_largest_sources(repo_root: pathlib.Path, top_n: int = 10) -> list[tuple[int, str]]:
    entries: list[tuple[int, str]] = []
    for rel_dir, exts in (
        ("app/src/main/java", (".kt",)),
        ("core-shared/src/main/kotlin", (".kt",)),
        ("app/src/main/cpp", (".cc", ".cpp")),
    ):
        base = repo_root / rel_dir
        if not base.is_dir():
            continue
        for path in base.rglob("*"):
            if path.is_file() and path.suffix in exts:
                text = path.read_text(encoding="utf-8", errors="replace")
                line_count = text.count("\n") + (1 if text and not text.endswith("\n") else 0)
                entries.append((line_count, path.relative_to(repo_root).as_posix()))
    entries.sort(key=lambda pair: (-pair[0], pair[1]))
    return entries[:top_n]


def run_audit(repo_root: pathlib.Path = REPO_ROOT) -> list[str]:
    errors: list[str] = []

    # 1. AGENTS.md length cap
    agents_md = repo_root / "AGENTS.md"
    if not agents_md.is_file():
        errors.append("Missing root AGENTS.md")
    else:
        n_lines = len(agents_md.read_text(encoding="utf-8").splitlines())
        if n_lines > MAX_AGENTS_LINES:
            errors.append(f"AGENTS.md exceeds {MAX_AGENTS_LINES} lines ({n_lines})")

    # 2. docs/manifest.yaml path integrity
    manifest_path = repo_root / "docs" / "manifest.yaml"
    if not manifest_path.is_file():
        errors.append("Missing docs/manifest.yaml")
    else:
        manifest_text = manifest_path.read_text(encoding="utf-8")
        for rel in MANIFEST_PATH_RE.findall(manifest_text):
            if not (repo_root / rel).exists():
                errors.append(f"Broken path in docs/manifest.yaml: {rel}")

    # 3. .agents/skills/*/SKILL.md frontmatter
    skills_dir = repo_root / ".agents" / "skills"
    if not skills_dir.is_dir():
        errors.append("Missing .agents/skills directory")
    else:
        skill_files = sorted(skills_dir.glob("*/SKILL.md"))
        if not skill_files:
            errors.append("No SKILL.md files found under .agents/skills/")
        for skill_file in skill_files:
            fm = parse_frontmatter(skill_file.read_text(encoding="utf-8"))
            if not fm.get("name") or not fm.get("description"):
                rel = skill_file.relative_to(repo_root).as_posix()
                errors.append(f"Skill missing name/description frontmatter: {rel}")

    # 4. Core docs/ddd/ files
    for rel in REQUIRED_DDD_DOCS:
        if not (repo_root / rel).is_file():
            errors.append(f"Missing required DDD doc: {rel}")

    return errors


def main() -> int:
    errors = run_audit(REPO_ROOT)
    largest = collect_largest_sources(REPO_ROOT, top_n=10)
    print("Top 10 largest Kotlin/C++ production files:")
    for line_count, rel in largest:
        print(f"  {line_count:5d}  {rel}")

    if errors:
        print("\nEntropy audit FAILED:")
        for err in errors:
            print(f"  - {err}")
        return 1

    print("\nEntropy audit PASSED.")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
