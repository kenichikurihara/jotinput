#!/usr/bin/env python3
"""
Packages verified English lexicon build artifacts into deterministic release bundles
for dedicated GitHub Release tags (`lexicon-YYYY.MM` and rolling `lexicon-latest`).

Generates:
  - english_case_lexicon.tsv / english_case_lexicon.tsv.gz
  - english_lower_vocab.txt / english_lower_vocab.txt.gz
  - english_spelling_vocab.txt / english_spelling_vocab.txt.gz
  - LICENSE_LEXICON.txt
  - SHA256SUMS.txt
  - lexicon-metadata.json
  - RELEASE_NOTES.md
"""

import argparse
import gzip
import hashlib
import json
import os
import re
import shutil
import subprocess
import sys
import time
import urllib.error
import urllib.request
from typing import Dict, Optional, Tuple

REPO_ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
DEFAULT_CASE_LEXICON = os.path.join(
    REPO_ROOT, "app", "src", "main", "resources", "english", "english_case_lexicon.tsv"
)
DEFAULT_LOWER_VOCAB = os.path.join(
    REPO_ROOT, "app", "src", "main", "resources", "english", "english_lower_vocab.txt"
)
DEFAULT_SPELLING_VOCAB = os.path.join(
    REPO_ROOT, "tools", "models", "english_spelling", "vocab.txt"
)

SNAPSHOT_TAG_REGEX = re.compile(r"^lexicon-[0-9]{4}\.[0-9]{2}(-[a-z0-9._-]+)?$")
ROLLING_TAG = "lexicon-latest"


def validate_snapshot_tag(tag: str) -> str:
    value = (tag or "").strip()
    if ".." in value or not SNAPSHOT_TAG_REGEX.fullmatch(value):
        raise ValueError(
            f"Invalid lexicon snapshot tag {tag!r}: expected format 'lexicon-YYYY.MM' "
            "(optionally followed by '-[a-z0-9._-]+')"
        )
    return value


def validate_release_tag(tag: str) -> str:
    value = (tag or "").strip()
    if value == ROLLING_TAG:
        return value
    return validate_snapshot_tag(value)


def extract_version_from_snapshot_tag(snapshot_tag: str) -> str:
    validated = validate_snapshot_tag(snapshot_tag)
    return validated[len("lexicon-") :]


def _resolve_git_sha(explicit_sha: Optional[str]) -> str:
    candidate = (explicit_sha or "").strip()
    if candidate:
        return candidate
    try:
        res = subprocess.run(
            ["git", "rev-parse", "HEAD"],
            cwd=REPO_ROOT,
            capture_output=True,
            text=True,
            check=True,
        )
        return res.stdout.strip()
    except Exception:
        return ""


def _sha256_file(path: str) -> str:
    h = hashlib.sha256()
    with open(path, "rb") as f:
        for chunk in iter(lambda: f.read(65536), b""):
            h.update(chunk)
    return h.hexdigest()


def _count_entries(path: str) -> int:
    count = 0
    with open(path, "r", encoding="utf-8") as f:
        for line in f:
            stripped = line.strip()
            if not stripped or stripped.startswith("#"):
                continue
            count += 1
    return count


def _write_deterministic_gzip(src_path: str, dst_gz_path: str) -> None:
    with open(src_path, "rb") as f_in, open(dst_gz_path, "wb") as raw_out:
        with gzip.GzipFile(filename="", mode="wb", compresslevel=9, fileobj=raw_out, mtime=0) as gz_out:
            shutil.copyfileobj(f_in, gz_out, length=65536)


def _format_size(num_bytes: int) -> str:
    if num_bytes < 1024:
        return f"{num_bytes} B"
    if num_bytes < 1024 * 1024:
        return f"{num_bytes / 1024.0:.1f} KB"
    return f"{num_bytes / (1024.0 * 1024.0):.2f} MB"


def _build_license_text(tag: str, snapshot_tag: str, git_sha: str) -> str:
    return (
        "JotInput English Lexicon Release Bundle - License & Attribution Notice\n"
        "=====================================================================\n\n"
        f"Release Tag: {tag}\n"
        f"Snapshot Tag: {snapshot_tag}\n"
        f"Source Commit: {git_sha or 'unknown'}\n\n"
        "1. JotInput Packaging, Statistical Aggregation & Scripts\n"
        "   - Copyright (c) 2026 kenichikurihara\n"
        "   - License: Apache License, Version 2.0\n"
        "   - Upstream: https://github.com/kenichikurihara/jotinput\n\n"
        "2. Upstream Linguistic Corpora & Lexical Sources Aggregated by\n"
        "   tools/build_english_case_model.py\n\n"
        "   Each generated statistical frequency / casing / vocabulary artifact\n"
        "   aggregates statistics derived from the following upstream sources,\n"
        "   each remaining subject to its respective license and attribution terms:\n\n"
        "   a) NLTK Seed Corpora (Brown, Reuters, Webtext)\n"
        "      - Derived word frequency & casing distributions (nltk_*_seed.*)\n"
        "      - Upstream: https://www.nltk.org/\n\n"
        "   b) GNU Aspell en_US Master Dictionary\n"
        "      - Upstream: http://aspell.net/\n\n"
        "   c) FUTO Swipe Vocabulary (vocab.txt)\n"
        "      - Attribution: \"Powered by FUTO Swipe\"\n"
        "      - Copyright (c) 2026 FUTO Holdings Inc.\n"
        "      - License: FUTO Model Weights License 1.0\n"
        "      - Upstream: https://huggingface.co/futo-org/futo-swipe\n\n"
        "   d) Debian Translation-en Package Descriptions\n"
        "      - Upstream: https://www.debian.org/\n"
        "      - Package metadata & descriptions under respective DFSG licenses.\n\n"
        "   e) Homebrew Formula & Cask Metadata (formulae.brew.sh)\n"
        "      - License: BSD 2-Clause License\n"
        "      - Upstream: https://github.com/Homebrew/brew\n\n"
        "   f) Mozc OSS Dictionary (dictionary00..09.txt)\n"
        "      - Copyright (c) 2010-2026 Google Inc. / Google LLC (3-Clause BSD)\n"
        "      - IPAdic: Copyright 2000-2003 Nara Institute of Science and Technology (NAIST) & ICOT\n"
        "      - Okinawa Dictionary: Public Domain Data\n"
        "      - Upstream: https://github.com/google/mozc\n\n"
        "   g) Mozc-UT External Dictionaries (ASCII proper-noun corpus statistics)\n"
        "      - mozcdic-ut-sudachidict: Apache License, Version 2.0 (Works Applications SudachiDict)\n"
        "      - mozcdic-ut-jawiki: Creative Commons Attribution-ShareAlike 3.0/4.0 (Japanese Wikipedia)\n"
        "      - Upstream: https://github.com/utuhiro78\n\n"
        "   h) llama.cpp GGUF Tokenizer Vocabularies (ggml-vocab-*.gguf)\n"
        "      - Copyright (c) 2023-2026 The ggml authors\n"
        "      - License: MIT License\n"
        "      - Upstream: https://github.com/ggml-org/llama.cpp\n"
    )


def _build_release_notes(
    tag: str,
    snapshot_tag: str,
    git_sha: str,
    run_id: int,
    assets: Dict[str, dict],
    audit_report_text: Optional[str],
) -> str:
    short_sha = git_sha[:7] if git_sha else "unknown"
    lines = [
        f"## JotInput English Lexicon (`{tag}`)",
        "",
        (
            f"Corpus-derived English truecasing, prefix completion, and spelling vocabulary bundle "
            f"(snapshot `{snapshot_tag}`, Run `#{run_id}`, commit `{git_sha or short_sha}`)."
        ),
        "",
        (
            "> **Note**: Published as a dedicated lexicon prerelease (`--prerelease --latest=false`) "
            "so GitHub `/releases/latest` remains pinned to official Android APK releases."
        ),
        "",
        "### Packaged Assets",
        "",
        "| Asset | Entries | Size |",
        "|---|---:|---:|",
    ]
    ordered_keys = [
        "caseLexicon",
        "caseLexiconGz",
        "lowerVocab",
        "lowerVocabGz",
        "spellingVocab",
        "spellingVocabGz",
        "license",
    ]
    for key in ordered_keys:
        info = assets[key]
        entry_str = f"{info['entryCount']:,}" if "entryCount" in info else "-"
        lines.append(f"| `{info['name']}` | {entry_str} | {_format_size(info['sizeBytes'])} |")
    lines.append("| `lexicon-metadata.json` | - | Machine-readable manifest |")
    lines.append("| `SHA256SUMS.txt` | - | SHA-256 verification sums |")

    if audit_report_text and audit_report_text.strip():
        lines.extend(["", "---", "", audit_report_text.strip()])

    return "\n".join(lines) + "\n"


def package_release(
    tag: str,
    snapshot_tag: str,
    out_dir: str,
    repo: str = "kenichikurihara/jotinput",
    git_sha: Optional[str] = None,
    run_id: int = 0,
    case_lexicon_path: str = DEFAULT_CASE_LEXICON,
    lower_vocab_path: str = DEFAULT_LOWER_VOCAB,
    spelling_vocab_path: str = DEFAULT_SPELLING_VOCAB,
    audit_report_path: Optional[str] = None,
    published_at_ms: Optional[int] = None,
) -> dict:
    validated_tag = validate_release_tag(tag)
    validated_snapshot = validate_snapshot_tag(snapshot_tag)
    version = extract_version_from_snapshot_tag(validated_snapshot)
    resolved_sha = _resolve_git_sha(git_sha)
    resolved_repo = (repo or "kenichikurihara/jotinput").strip()
    if "/" not in resolved_repo:
        raise ValueError(f"Invalid GitHub repository slug {repo!r}: expected 'owner/repo'")

    inputs = [
        ("caseLexicon", "english_case_lexicon.tsv", case_lexicon_path),
        ("lowerVocab", "english_lower_vocab.txt", lower_vocab_path),
        ("spellingVocab", "english_spelling_vocab.txt", spelling_vocab_path),
    ]
    for _, label, src_path in inputs:
        if not os.path.isfile(src_path):
            raise FileNotFoundError(f"Missing input lexicon file for {label}: {src_path}")
        if os.path.getsize(src_path) <= 0:
            raise ValueError(f"Input lexicon file for {label} is empty: {src_path}")

    os.makedirs(out_dir, exist_ok=True)

    base_download_url = f"https://github.com/{resolved_repo}/releases/download/{validated_tag}"
    assets: Dict[str, dict] = {}
    checksum_targets = []

    for key, raw_name, src_path in inputs:
        entry_count = _count_entries(src_path)
        if entry_count <= 0:
            raise ValueError(f"Input lexicon file for {raw_name} has 0 valid entries: {src_path}")

        dst_raw = os.path.join(out_dir, raw_name)
        shutil.copyfile(src_path, dst_raw)
        gz_name = f"{raw_name}.gz"
        dst_gz = os.path.join(out_dir, gz_name)
        _write_deterministic_gzip(dst_raw, dst_gz)

        assets[key] = {
            "name": raw_name,
            "downloadUrl": f"{base_download_url}/{raw_name}",
            "sizeBytes": os.path.getsize(dst_raw),
            "sha256": _sha256_file(dst_raw),
            "entryCount": entry_count,
        }
        assets[f"{key}Gz"] = {
            "name": gz_name,
            "downloadUrl": f"{base_download_url}/{gz_name}",
            "sizeBytes": os.path.getsize(dst_gz),
            "sha256": _sha256_file(dst_gz),
            "entryCount": entry_count,
        }
        checksum_targets.extend([raw_name, gz_name])

    license_name = "LICENSE_LEXICON.txt"
    license_path = os.path.join(out_dir, license_name)
    with open(license_path, "w", encoding="utf-8") as f_lic:
        f_lic.write(_build_license_text(validated_tag, validated_snapshot, resolved_sha))
    assets["license"] = {
        "name": license_name,
        "downloadUrl": f"{base_download_url}/{license_name}",
        "sizeBytes": os.path.getsize(license_path),
        "sha256": _sha256_file(license_path),
    }
    checksum_targets.append(license_name)

    sha_by_name = {info["name"]: info["sha256"] for info in assets.values()}
    sums_path = os.path.join(out_dir, "SHA256SUMS.txt")
    with open(sums_path, "w", encoding="utf-8") as f_sums:
        for fname in sorted(checksum_targets):
            f_sums.write(f"{sha_by_name[fname]}  {fname}\n")

    ts_ms = int(published_at_ms if published_at_ms is not None else time.time() * 1000)
    metadata = {
        "schemaVersion": 1,
        "tag": validated_tag,
        "snapshotTag": validated_snapshot,
        "version": version,
        "gitSha": resolved_sha,
        "publishedAtMs": ts_ms,
        "runId": int(run_id),
        "assets": assets,
    }
    metadata_path = os.path.join(out_dir, "lexicon-metadata.json")
    with open(metadata_path, "w", encoding="utf-8") as f_meta:
        json.dump(metadata, f_meta, indent=2)
        f_meta.write("\n")

    audit_text = None
    if audit_report_path and os.path.isfile(audit_report_path):
        with open(audit_report_path, "r", encoding="utf-8") as f_audit:
            audit_text = f_audit.read()

    notes_path = os.path.join(out_dir, "RELEASE_NOTES.md")
    with open(notes_path, "w", encoding="utf-8") as f_notes:
        f_notes.write(
            _build_release_notes(
                tag=validated_tag,
                snapshot_tag=validated_snapshot,
                git_sha=resolved_sha,
                run_id=int(run_id),
                assets=assets,
                audit_report_text=audit_text,
            )
        )

    return metadata


ENGLISH_CORE_ASSET_KEYS = ("caseLexicon", "lowerVocab", "spellingVocab")


def fetch_published_english_metadata(
    repo: str = "kenichikurihara/jotinput",
    timeout: int = 15,
    max_bytes: int = 1048576,
) -> Tuple[Optional[dict], Optional[str]]:
    resolved_repo = (repo or "kenichikurihara/jotinput").strip()
    if "/" not in resolved_repo:
        return None, f"Invalid GitHub repository slug {repo!r}: expected 'owner/repo'"
    url = f"https://github.com/{resolved_repo}/releases/download/{ROLLING_TAG}/lexicon-metadata.json"
    req = urllib.request.Request(
        url,
        headers={
            "User-Agent": "JotInput-LexiconPipeline/1.0",
            "Accept": "application/json",
        },
        method="GET",
    )
    try:
        with urllib.request.urlopen(req, timeout=timeout) as resp:
            if int(getattr(resp, "status", 200)) == 404:
                return None, None
            raw = resp.read(max_bytes + 1)
            if len(raw) > max_bytes:
                raw = raw[:max_bytes]
            data = json.loads(raw.decode("utf-8", errors="replace"))
            if not isinstance(data, dict):
                return None, f"Invalid metadata JSON root type at {url}"
            return data, None
    except urllib.error.HTTPError as exc:
        if exc.code == 404:
            return None, None
        return None, f"HTTP {exc.code} fetching {url}"
    except urllib.error.URLError as exc:
        return None, f"Network error fetching {url}: {exc.reason}"
    except Exception as exc:
        return None, str(exc)


def compare_english_release_content(
    local_metadata: dict,
    published_metadata: Optional[dict],
) -> dict:
    """
    Compares core payload SHA-256 hashes (caseLexicon, lowerVocab, spellingVocab)
    of a packaged English lexicon bundle against the currently published `lexicon-latest`
    metadata, deliberately ignoring LICENSE_LEXICON.txt (which embeds tag/gitSha)
    and volatile metadata fields (publishedAtMs, gitSha, runId, tag, snapshotTag,
    version, downloadUrl).
    """
    if published_metadata is None:
        return {
            "changed": True,
            "reason": "not_yet_published",
            "changedAssets": list(ENGLISH_CORE_ASSET_KEYS),
            "publishedTag": "",
            "publishedAtMs": 0,
        }

    local_assets = local_metadata.get("assets") if isinstance(local_metadata.get("assets"), dict) else {}
    pub_assets = (
        published_metadata.get("assets") if isinstance(published_metadata.get("assets"), dict) else {}
    )

    def _asset_sha(assets_map: dict, key: str) -> str:
        entry = assets_map.get(key)
        if not isinstance(entry, dict):
            return ""
        val = entry.get("sha256")
        return str(val).strip().lower() if val is not None else ""

    changed_assets = [
        key
        for key in ENGLISH_CORE_ASSET_KEYS
        if _asset_sha(local_assets, key) != _asset_sha(pub_assets, key)
    ]

    return {
        "changed": bool(changed_assets),
        "reason": "content_changed" if changed_assets else "up_to_date",
        "changedAssets": changed_assets,
        "publishedTag": str(published_metadata.get("snapshotTag") or published_metadata.get("tag") or ""),
        "publishedAtMs": int(published_metadata.get("publishedAtMs") or 0),
    }


def main() -> None:
    parser = argparse.ArgumentParser(description="Package English lexicon assets for GitHub Releases")
    parser.add_argument("--tag", default=None, help="Target release tag (e.g. lexicon-latest or lexicon-2026.12)")
    parser.add_argument("--snapshot-tag", default=None, help="Monthly snapshot tag (e.g. lexicon-2026.12)")
    parser.add_argument("--out-dir", default=None, help="Output directory for packaged release assets")
    parser.add_argument(
        "--repo",
        default=os.environ.get("GITHUB_REPOSITORY", "kenichikurihara/jotinput"),
        help="GitHub repository slug (owner/repo)",
    )
    parser.add_argument(
        "--git-sha",
        default=os.environ.get("GITHUB_SHA", ""),
        help="Git commit SHA associated with this lexicon build",
    )
    parser.add_argument(
        "--run-id",
        type=int,
        default=int(os.environ.get("GITHUB_RUN_ID", "0") or "0"),
        help="CI workflow run ID",
    )
    parser.add_argument("--case-lexicon", default=DEFAULT_CASE_LEXICON, help="Path to english_case_lexicon.tsv")
    parser.add_argument("--lower-vocab", default=DEFAULT_LOWER_VOCAB, help="Path to english_lower_vocab.txt")
    parser.add_argument("--spelling-vocab", default=DEFAULT_SPELLING_VOCAB, help="Path to english spelling vocab.txt")
    parser.add_argument("--audit-report", default=None, help="Optional Markdown audit report to embed in release notes")
    parser.add_argument(
        "--check-diff-against-latest",
        action="store_true",
        help="Compare a packaged lexicon-metadata.json against the live lexicon-latest release and print JSON",
    )
    parser.add_argument(
        "--metadata-path",
        default=None,
        help="Path to local lexicon-metadata.json (required with --check-diff-against-latest)",
    )
    parser.add_argument("--timeout", type=int, default=15, help="HTTP timeout in seconds for metadata checks")
    parser.add_argument(
        "--fail-on-error",
        action="store_true",
        help="Exit non-zero if fetching published lexicon-metadata.json fails",
    )
    args = parser.parse_args()

    if args.check_diff_against_latest:
        if not args.metadata_path:
            parser.error("--metadata-path is required when --check-diff-against-latest is specified")
        with open(args.metadata_path, "r", encoding="utf-8") as f_meta:
            local_meta = json.load(f_meta)
        if not isinstance(local_meta, dict):
            sys.stderr.write(f"ERROR: Invalid metadata JSON root type in {args.metadata_path}\n")
            sys.exit(1)
        pub_meta, err = fetch_published_english_metadata(repo=args.repo, timeout=args.timeout)
        if err:
            result = {
                "changed": True,
                "reason": "metadata_fetch_error",
                "changedAssets": [],
                "publishedTag": "",
                "publishedAtMs": 0,
                "error": err,
            }
            print(json.dumps(result, indent=2))
            if args.fail_on_error:
                sys.exit(1)
            return
        result = compare_english_release_content(local_meta, pub_meta)
        print(json.dumps(result, indent=2))
        return

    if not args.tag or not args.snapshot_tag or not args.out_dir:
        parser.error("--tag, --snapshot-tag, and --out-dir are required unless --check-diff-against-latest is set")

    try:
        metadata = package_release(
            tag=args.tag,
            snapshot_tag=args.snapshot_tag,
            out_dir=args.out_dir,
            repo=args.repo,
            git_sha=args.git_sha,
            run_id=args.run_id,
            case_lexicon_path=args.case_lexicon,
            lower_vocab_path=args.lower_vocab,
            spelling_vocab_path=args.spelling_vocab,
            audit_report_path=args.audit_report,
        )
    except Exception as exc:
        sys.stderr.write(f"ERROR: Failed to package lexicon release: {exc}\n")
        sys.exit(1)

    print(
        f"Packaged lexicon release '{metadata['tag']}' (snapshot={metadata['snapshotTag']}) "
        f"into {args.out_dir}"
    )


if __name__ == "__main__":
    main()
