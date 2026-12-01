#!/usr/bin/env python3
"""
Fetches reproducible upstream English corpora into tools/data_sources/english_corpora/
for periodic vocabulary ingestion:
  1. Debian Testing/Stable Translation-en.xz (OSS/tech English package prose)
  2. Homebrew Core formula.json & cask.json (modern CLI/SaaS/desktop tool metadata)
  3. Mozc-UT jawiki & sudachidict .txt.bz2 (monthly Japanese-English Wikipedia & modern entities)
  4. Mozc OSS dictionary00..09.txt (canonical Japanese IME English vocabulary)
  5. Multi-LLM GGUF tokenizer vocabs via llama.cpp sparse checkout (or cached local clone)
"""

import argparse
import datetime
import glob
import gzip
import json
import os
import shutil
import subprocess
import sys
import time
import urllib.error
import urllib.request

REPO_ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
OUT_DIR = os.path.join(REPO_ROOT, "tools", "data_sources", "english_corpora")
MANIFEST_PATH = os.path.join(OUT_DIR, "manifest.json")
MIN_GGUF_FILES = 3
LLAMA_CPP_REPO_URL = "https://github.com/ggml-org/llama.cpp.git"

MOZC_OSS_SOURCES = [
    {
        "name": f"mozc_oss_dictionary{i:02d}",
        "filename": f"mozc_oss/dictionary{i:02d}.txt",
        "urls": [
            f"https://raw.githubusercontent.com/google/mozc/master/src/data/dictionary_oss/dictionary{i:02d}.txt",
        ],
        "gunzip": True,
    }
    for i in range(10)
]

SOURCES = [
    {
        "name": "debian_translation_en",
        "filename": "debian_translation_en.xz",
        "urls": [
            "https://deb.debian.org/debian/dists/trixie/main/i18n/Translation-en.xz",
            "https://deb.debian.org/debian/dists/bookworm/main/i18n/Translation-en.xz",
            "https://deb.debian.org/debian/dists/sid/main/i18n/Translation-en.xz",
        ],
        "gunzip": False,
    },
    {
        "name": "homebrew_formula",
        "filename": "homebrew_formula.json",
        "urls": ["https://formulae.brew.sh/api/formula.json"],
        "gunzip": True,
    },
    {
        "name": "homebrew_cask",
        "filename": "homebrew_cask.json",
        "urls": ["https://formulae.brew.sh/api/cask.json"],
        "gunzip": True,
    },
    {
        "name": "mozcdic_ut_jawiki",
        "filename": "mozcdic-ut-jawiki.txt.bz2",
        "urls": [
            "https://raw.githubusercontent.com/utuhiro78/mozcdic-ut-jawiki/master/mozcdic-ut-jawiki.txt.bz2",
        ],
        "gunzip": False,
    },
    {
        "name": "mozcdic_ut_sudachidict",
        "filename": "mozcdic-ut-sudachidict.txt.bz2",
        "urls": [
            "https://raw.githubusercontent.com/utuhiro78/mozcdic-ut-sudachidict/master/mozcdic-ut-sudachidict.txt.bz2",
        ],
        "gunzip": False,
    },
] + MOZC_OSS_SOURCES


def is_fresh(path, max_age_hours):
    if not os.path.exists(path) or os.path.getsize(path) == 0:
        return False
    age_seconds = time.time() - os.path.getmtime(path)
    return age_seconds <= max_age_hours * 3600.0


def fetch_url(url, dest_path, allow_gunzip=False, timeout=60):
    tmp_path = dest_path + ".tmp"
    headers = {"User-Agent": "JotInput-LexiconPipeline/1.0"}
    if allow_gunzip:
        headers["Accept-Encoding"] = "gzip"
    req = urllib.request.Request(url, headers=headers)
    try:
        with urllib.request.urlopen(req, timeout=timeout) as resp:
            status = getattr(resp, "status", 200)
            if status != 200:
                raise RuntimeError(f"HTTP {status} for {url}")
            last_modified = resp.headers.get("Last-Modified")
            etag = resp.headers.get("ETag")
            content_encoding = (resp.headers.get("Content-Encoding") or "").lower()

            if allow_gunzip and "gzip" in content_encoding:
                with gzip.GzipFile(fileobj=resp) as gz_in, open(tmp_path, "wb") as out_f:
                    while True:
                        chunk = gz_in.read(65536)
                        if not chunk:
                            break
                        out_f.write(chunk)
            else:
                with open(tmp_path, "wb") as out_f:
                    head = resp.read(2)
                    if not head:
                        raise RuntimeError(f"Empty response for {url}")
                    if allow_gunzip and head == b"\x1f\x8b":
                        rest = resp.read()
                        out_f.write(gzip.decompress(head + rest))
                    else:
                        out_f.write(head)
                        while True:
                            chunk = resp.read(65536)
                            if not chunk:
                                break
                            out_f.write(chunk)

        if os.path.getsize(tmp_path) == 0:
            raise RuntimeError(f"Downloaded 0 bytes for {url}")
        os.replace(tmp_path, dest_path)
        return {
            "url": url,
            "bytes": os.path.getsize(dest_path),
            "last_modified": last_modified,
            "etag": etag,
        }
    except Exception:
        if os.path.exists(tmp_path):
            try:
                os.remove(tmp_path)
            except OSError:
                pass
        raise


def fetch_gguf_vocabs(out_dir, repo_root, force=False, max_age_hours=24.0):
    """Acquire Multi-LLM GGUF tokenizer vocabs via local clone reuse or sparse checkout."""
    local_glob = os.path.join(repo_root, "tools", "llama_cpp_src", "models", "ggml-vocab-*.gguf")
    local_files = sorted(p for p in glob.glob(local_glob) if os.path.isfile(p) and os.path.getsize(p) > 0)
    if not force and len(local_files) >= MIN_GGUF_FILES:
        total_bytes = sum(os.path.getsize(p) for p in local_files)
        print(f"[SKIP local] llama.cpp GGUF vocabs ({len(local_files)} files, {total_bytes} bytes)")
        return {
            "status": "reused_local_llama_cpp",
            "files": len(local_files),
            "bytes": total_bytes,
            "dir": "tools/llama_cpp_src/models",
        }

    gguf_dir = os.path.join(out_dir, "gguf_vocabs")
    cached_files = sorted(glob.glob(os.path.join(gguf_dir, "ggml-vocab-*.gguf")))
    if not force and len(cached_files) >= MIN_GGUF_FILES and all(is_fresh(p, max_age_hours) for p in cached_files):
        total_bytes = sum(os.path.getsize(p) for p in cached_files)
        print(f"[SKIP fresh] gguf_vocabs/ ({len(cached_files)} files, {total_bytes} bytes)")
        return {
            "status": "cached_fresh",
            "files": len(cached_files),
            "bytes": total_bytes,
            "dir": os.path.relpath(gguf_dir, repo_root),
        }

    tmp_clone = gguf_dir + ".clone.tmp"
    stage_dir = gguf_dir + ".stage.tmp"
    shutil.rmtree(tmp_clone, ignore_errors=True)
    shutil.rmtree(stage_dir, ignore_errors=True)

    try:
        print(f"[FETCH] Sparse-cloning {LLAMA_CPP_REPO_URL} (/models/ggml-vocab-*.gguf) ...")
        subprocess.run(
            ["git", "clone", "--quiet", "--depth", "1", "--filter=blob:none", "--no-checkout", LLAMA_CPP_REPO_URL, tmp_clone],
            check=True,
        )
        subprocess.run(["git", "-C", tmp_clone, "sparse-checkout", "init", "--no-cone"], check=True)
        subprocess.run(["git", "-C", tmp_clone, "sparse-checkout", "set", "/models/ggml-vocab-*.gguf"], check=True)
        subprocess.run(["git", "-C", tmp_clone, "checkout", "--quiet"], check=True)

        cloned_files = sorted(
            p for p in glob.glob(os.path.join(tmp_clone, "models", "ggml-vocab-*.gguf"))
            if os.path.isfile(p) and os.path.getsize(p) > 0
        )
        if len(cloned_files) < MIN_GGUF_FILES:
            raise RuntimeError(
                f"Expected >= {MIN_GGUF_FILES} ggml-vocab-*.gguf files, found {len(cloned_files)}"
            )

        os.makedirs(stage_dir, exist_ok=True)
        for src_file in cloned_files:
            shutil.copy2(src_file, os.path.join(stage_dir, os.path.basename(src_file)))

        if os.path.exists(gguf_dir):
            shutil.rmtree(gguf_dir)
        os.replace(stage_dir, gguf_dir)
        staged_files = sorted(glob.glob(os.path.join(gguf_dir, "ggml-vocab-*.gguf")))
        total_bytes = sum(os.path.getsize(p) for p in staged_files)
        print(f"  [OK] gguf_vocabs/ ({len(staged_files)} files, {total_bytes} bytes)")
        return {
            "status": "downloaded",
            "files": len(staged_files),
            "bytes": total_bytes,
            "dir": os.path.relpath(gguf_dir, repo_root),
            "url": LLAMA_CPP_REPO_URL,
        }
    finally:
        shutil.rmtree(tmp_clone, ignore_errors=True)
        shutil.rmtree(stage_dir, ignore_errors=True)


def main():
    parser = argparse.ArgumentParser(description="Fetch upstream English corpora for periodic ingestion")
    parser.add_argument("--force", action="store_true", help="Re-download even if cached files are fresh")
    parser.add_argument("--max-age-hours", type=float, default=24.0, help="Skip download if newer than this many hours")
    parser.add_argument("--strict", action="store_true", help="Exit non-zero if any source fails to download")
    args = parser.parse_args()

    os.makedirs(OUT_DIR, exist_ok=True)
    prev_manifest = {}
    if os.path.exists(MANIFEST_PATH):
        try:
            with open(MANIFEST_PATH, "r", encoding="utf-8") as f:
                prev_manifest = json.load(f).get("sources", {})
        except Exception:
            prev_manifest = {}

    manifest_sources = {}
    failures = []
    now_iso = datetime.datetime.now(datetime.timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ")

    for src in SOURCES:
        name = src["name"]
        dest_path = os.path.join(OUT_DIR, src["filename"])
        os.makedirs(os.path.dirname(dest_path), exist_ok=True)
        if not args.force and is_fresh(dest_path, args.max_age_hours):
            cached = dict(prev_manifest.get(name, {}))
            cached.update({
                "file": src["filename"],
                "bytes": os.path.getsize(dest_path),
                "status": "cached_fresh",
            })
            manifest_sources[name] = cached
            print(f"[SKIP fresh] {src['filename']} ({cached['bytes']} bytes)")
            continue

        last_err = None
        downloaded_meta = None
        for url in src["urls"]:
            try:
                print(f"[FETCH] {url} -> {src['filename']} ...")
                downloaded_meta = fetch_url(url, dest_path, allow_gunzip=src["gunzip"])
                break
            except Exception as exc:
                last_err = exc
                print(f"  [WARN] Failed {url}: {exc}", file=sys.stderr)

        if downloaded_meta is not None:
            downloaded_meta.update({
                "file": src["filename"],
                "fetched_at": now_iso,
                "status": "downloaded",
            })
            manifest_sources[name] = downloaded_meta
            print(f"  [OK] {src['filename']} ({downloaded_meta['bytes']} bytes)")
        else:
            failures.append((name, str(last_err)))
            manifest_sources[name] = {
                "file": src["filename"],
                "bytes": os.path.getsize(dest_path) if os.path.exists(dest_path) else 0,
                "status": "failed",
                "error": str(last_err),
            }

    try:
        gguf_meta = fetch_gguf_vocabs(
            OUT_DIR,
            REPO_ROOT,
            force=args.force,
            max_age_hours=args.max_age_hours,
        )
        if gguf_meta.get("files", 0) < MIN_GGUF_FILES:
            raise RuntimeError(
                f"Expected >= {MIN_GGUF_FILES} GGUF vocab files, got {gguf_meta.get('files', 0)}"
            )
        if gguf_meta.get("status") == "downloaded":
            gguf_meta["fetched_at"] = now_iso
        manifest_sources["llama_cpp_gguf_vocabs"] = gguf_meta
    except Exception as exc:
        print(f"  [WARN] Failed llama_cpp_gguf_vocabs: {exc}", file=sys.stderr)
        failures.append(("llama_cpp_gguf_vocabs", str(exc)))
        manifest_sources["llama_cpp_gguf_vocabs"] = {
            "status": "failed",
            "error": str(exc),
        }

    manifest = {
        "generated_at": now_iso,
        "sources": manifest_sources,
    }
    manifest_tmp = MANIFEST_PATH + ".tmp"
    with open(manifest_tmp, "w", encoding="utf-8") as f:
        json.dump(manifest, f, indent=2, sort_keys=True)
        f.write("\n")
    os.replace(manifest_tmp, MANIFEST_PATH)

    if failures and args.strict:
        print(f"Strict fetch failed for {len(failures)} source(s): {failures}", file=sys.stderr)
        sys.exit(1)
    if failures:
        print(f"Completed with {len(failures)} warning(s).", file=sys.stderr)


if __name__ == "__main__":
    main()
