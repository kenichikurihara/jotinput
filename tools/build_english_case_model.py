#!/usr/bin/env python3
"""
Builds corpus-derived statistical English capitalization / truecasing models and
unified prefix/typo vocabulary:

1. app/src/main/resources/english/english_case_lexicon.tsv
   - Empirical P_lex(surface | lower_word) aggregated across:
     (A) General English prose: NLTK Brown/Reuters/Webtext (or immutable NLTK seed)
     (B) Debian English prose: /var/lib/apt/lists/*Translation-en & third-party Packages
     (C) Multi-LLM tokenizer consensus: ggml-vocab-*.gguf (>=3 tokenizers) & docs/*.md prose
     (D) Mozc OSS English dictionary surfaces
     (E) FUTO Swipe vocab.txt + Aspell en_US
   - Includes apostrophe-stripped contraction mappings (e.g., im -> I'm, ive -> I've).
   - Filters out regular noun possessives ('s) so prefix completions stay clean.
2. app/src/main/resources/english/english_lower_vocab.txt
   - Known lowercase English vocabulary with log-frequency (`word\\tlog_freq`),
     strictly guarded against acronym pollution for OOV acronym detection.
3. app/src/main/resources/english/english_acro_char_lm.tsv
   - 2-state Character Bigram LM log-likelihood ratios: log P_acro(b|a) - log P_word(b|a).
4. app/src/main/resources/english/english_abbrev_eos.tsv
   - Empirical P(EOS | token, '.') for Punkt-style sentence boundary disambiguation.
5. tools/models/english_spelling/vocab.txt
   - Unified vocabulary sorted by descending corpus frequency (preserving canonical casing)
     for native C++ EnglishSpellEngine SymSpell & prefix completion.
"""

import argparse
import bz2
import glob
import json
import lzma
import math
import os
import re
import struct
import subprocess
import sys
from collections import Counter, defaultdict

REPO_ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
UPSTREAM_CORPORA_DIR = os.path.join(REPO_ROOT, "tools", "data_sources", "english_corpora")
FUTO_VOCAB_PATH = os.path.join(REPO_ROOT, "tools", "futo_swipe", "vocab.txt")
MOZC_OSS_DIR = os.path.join(REPO_ROOT, "tools", "mozc", "src", "data", "dictionary_oss")
GGUF_VOCAB_GLOB = os.path.join(REPO_ROOT, "tools", "llama_cpp_src", "models", "ggml-vocab-*.gguf")
DOCS_GLOB = os.path.join(REPO_ROOT, "docs", "*.md")
SEED_LEXICON_PATH = os.path.join(REPO_ROOT, "tools", "models", "english_spelling", "nltk_case_lexicon_seed.tsv")
SEED_LOWER_PATH = os.path.join(REPO_ROOT, "tools", "models", "english_spelling", "nltk_lower_vocab_seed.txt")
SPELL_VOCAB_PATH = os.path.join(REPO_ROOT, "tools", "models", "english_spelling", "vocab.txt")
OUT_DIR = os.path.join(REPO_ROOT, "app", "src", "main", "resources", "english")

MAX_CASE_LEXICON_ENTRIES = 45_000
MAX_LOWER_VOCAB_ENTRIES = 85_000
MAX_SPELL_VOCAB_ENTRIES = 120_000
MIN_STRICT_GGUF_FILES = 3
MIN_STRICT_MOZC_OSS_FILES = 10
MIN_STRICT_MOZC_UT_FILES = 2

WORD_RE = re.compile(r"^[A-Za-z][A-Za-z0-9'\-]{1,28}$")
ALPHA_ONLY_RE = re.compile(r"^[A-Za-z]+$")
URL_EMAIL_SLUG_RE = re.compile(
    r"https?://\S+|www\.\S+|[a-z0-9_.\-]+@[a-z0-9_.\-]+|\b[a-z0-9]+(?:-[a-z0-9]+){2,}\b"
)
PROSE_TOK_RE = re.compile(r"(?<![/\.\-_])\b([A-Za-z][A-Za-z0-9']{1,28})\b(?![/\.\-_])")
CODE_AND_QUOTES_RE = re.compile(r"```.*?```|`[^`]+`|'[^'\n]+'|\"[^\"\n]+\"", re.S)
DOCS_TOK_RE = re.compile(r"\b([A-Za-z][A-Za-z0-9]{2,18})\b")

KOTLIN_IDENTIFIER_SUFFIXES = (
    "Activity", "Service", "Manager", "Repository", "Engine", "Test",
    "Judgement", "Detector", "Processor", "Arbitrator", "Adapter",
    "Downloader", "Tracker", "View", "Model", "Policy", "Result",
    "Event", "Store", "Bridge", "Helper", "Dialog", "Fragment",
    "Factory", "Builder", "Parser", "Scorer", "Ranker", "Validator",
    "Cache", "State", "Action", "Params", "Config", "Utils",
    "Entry", "Node", "Token", "Candidate", "Candidates", "Table",
    "Spec", "Specs", "Report", "Mode", "Shape", "Variant", "Variants",
)

VALID_CONTRACTIONS = {
    "i'm", "i've", "i'll", "i'd",
    "let's", "don't", "can't", "won't", "it's",
    "that's", "what's", "there's", "here's",
    "you're", "you've", "you'll", "you'd",
    "we're", "we've", "we'll", "we'd",
    "they're", "they've", "they'll", "they'd",
    "didn't", "doesn't", "isn't", "aren't",
    "wasn't", "weren't", "haven't", "hasn't", "hadn't",
    "wouldn't", "couldn't", "shouldn't", "mustn't",
    "ain't", "ma'am", "o'clock", "y'all",
    "he's", "she's", "who's", "how's", "where's", "when's", "why's",
    "he'd", "she'd", "he'll", "she'll", "that'll", "it'll",
    "a's", "abcs",
}

NLTK_PROSE_WEIGHT = 4.0


def is_all_caps_headline(tokens):
    alpha_toks = [t for t in tokens if any(c.isalpha() for c in t)]
    if len(alpha_toks) < 2:
        return False
    upper_cnt = sum(1 for t in alpha_toks if len(t) > 1 and t.isupper())
    return (upper_cnt / len(alpha_toks)) > 0.40


def is_camel_or_mixed(word):
    return any(c.islower() for c in word) and any(c.isupper() for c in word[1:])


def resolve_gguf_files(upstream_dir=None, legacy_glob=None):
    """Resolve Tier 4 GGUF vocab files, preferring fetched corpora over legacy local llama.cpp."""
    up_dir = UPSTREAM_CORPORA_DIR if upstream_dir is None else upstream_dir
    leg_glob = GGUF_VOCAB_GLOB if legacy_glob is None else legacy_glob
    fetched = sorted(
        p for p in glob.glob(os.path.join(up_dir, "gguf_vocabs", "ggml-vocab-*.gguf"))
        if os.path.isfile(p) and os.path.getsize(p) > 0
    )
    if len(fetched) >= MIN_STRICT_GGUF_FILES:
        return fetched, "fetched"
    legacy = sorted(
        p for p in glob.glob(leg_glob)
        if os.path.isfile(p) and os.path.getsize(p) > 0
    )
    if legacy:
        return legacy, "local_llama_cpp"
    return [], "missing"


def resolve_mozc_oss_files(upstream_dir=None, legacy_dir=None):
    """Resolve Tier 3A Mozc OSS dictionary files, preferring fetched corpora over legacy local mozc."""
    up_dir = UPSTREAM_CORPORA_DIR if upstream_dir is None else upstream_dir
    leg_dir = MOZC_OSS_DIR if legacy_dir is None else legacy_dir
    fetched = sorted(
        p for p in glob.glob(os.path.join(up_dir, "mozc_oss", "dictionary*.txt"))
        if os.path.isfile(p) and os.path.getsize(p) > 0
    )
    if fetched:
        return fetched, "fetched"
    legacy = sorted(
        p for p in glob.glob(os.path.join(leg_dir, "dictionary*.txt"))
        if os.path.isfile(p) and os.path.getsize(p) > 0
    )
    if legacy:
        return legacy, "local_mozc"
    return [], "missing"


def validate_strict_sources(stats):
    """Return failure messages when any required corpus tier is missing or incomplete."""
    failures = []
    if not stats.get("used_live_nltk") and (
        stats.get("nltk_lex_seed", 0) <= 0 or stats.get("nltk_lower_seed", 0) <= 0
    ):
        failures.append(
            f"Tier 1 NLTK seed missing/empty (lex={stats.get('nltk_lex_seed', 0)}, lower={stats.get('nltk_lower_seed', 0)})"
        )
    if stats.get("futo_words", 0) <= 0 or stats.get("aspell_words", 0) <= 0:
        failures.append(
            f"Tier 1 FUTO/Aspell missing/empty (futo={stats.get('futo_words', 0)}, aspell={stats.get('aspell_words', 0)})"
        )
    if stats.get("debian_source") != "fetched_xz" or stats.get("debian_files", 0) < 1:
        failures.append(
            f"Tier 2A Debian Translation-en.xz required in --strict mode (source={stats.get('debian_source')}, files={stats.get('debian_files', 0)})"
        )
    if stats.get("homebrew_formulas", 0) <= 0 or stats.get("homebrew_casks", 0) <= 0:
        failures.append(
            f"Tier 2B Homebrew metadata missing/empty (formulas={stats.get('homebrew_formulas', 0)}, casks={stats.get('homebrew_casks', 0)})"
        )
    if stats.get("mozc_oss_files", 0) < MIN_STRICT_MOZC_OSS_FILES:
        failures.append(
            f"Tier 3A Mozc OSS requires >= {MIN_STRICT_MOZC_OSS_FILES} files, got {stats.get('mozc_oss_files', 0)} (source={stats.get('mozc_oss_source')})"
        )
    if stats.get("mozc_ut_files", 0) < MIN_STRICT_MOZC_UT_FILES:
        failures.append(
            f"Tier 3B Mozc-UT requires >= {MIN_STRICT_MOZC_UT_FILES} files, got {stats.get('mozc_ut_files', 0)}"
        )
    if stats.get("gguf_files", 0) < MIN_STRICT_GGUF_FILES:
        failures.append(
            f"Tier 4 GGUF vocabs require >= {MIN_STRICT_GGUF_FILES} files, got {stats.get('gguf_files', 0)} (source={stats.get('gguf_source')})"
        )
    if stats.get("docs_files", 0) < 1:
        failures.append(
            f"Tier 5 Docs prose requires >= 1 markdown file, got {stats.get('docs_files', 0)}"
        )
    return failures


def read_gguf_tokens(path):
    try:
        with open(path, "rb") as f:
            if f.read(4) != b"GGUF":
                return []
            _, _, n_kv = struct.unpack("<IQQ", f.read(20))

            def read_str():
                n = struct.unpack("<Q", f.read(8))[0]
                return f.read(n)

            def skip_val(vtype):
                if vtype in (0, 1, 7):
                    f.read(1)
                elif vtype in (2, 3):
                    f.read(2)
                elif vtype in (4, 5, 6):
                    f.read(4)
                elif vtype in (10, 11, 12):
                    f.read(8)
                elif vtype == 8:
                    read_str()
                elif vtype == 9:
                    etype, cnt = struct.unpack("<IQ", f.read(12))
                    for _ in range(cnt):
                        skip_val(etype)

            for _ in range(n_kv):
                key = read_str().decode("utf-8", errors="ignore")
                vtype = struct.unpack("<I", f.read(4))[0]
                if key == "tokenizer.ggml.tokens" and vtype == 9:
                    _, cnt = struct.unpack("<IQ", f.read(12))
                    return [read_str().decode("utf-8", errors="ignore") for _ in range(cnt)]
                skip_val(vtype)
    except Exception:
        return []
    return []


def load_nltk_live(case_counts, lower_prose_counts, seed_lower_set, contraction_keys,
                   acro_types, word_types, period_mid_counts, period_eos_counts):
    try:
        import nltk
        nltk_dir = os.environ.get("NLTK_DATA", "/tmp/nltk_priv")
        nltk.data.path.insert(0, nltk_dir)
        from nltk.corpus import brown, reuters, webtext
        all_sents = list(brown.sents()) + list(reuters.sents()) + list(webtext.sents())
    except Exception:
        return False

    raw_case = defaultdict(Counter)
    raw_lower = Counter()

    for sent in all_sents:
        if not sent or is_all_caps_headline(sent):
            continue

        first_idx = 0
        while first_idx < len(sent) and not any(c.isalpha() for c in sent[first_idx]):
            first_idx += 1

        for i, tok in enumerate(sent):
            if len(tok) >= 2 and tok.endswith(".") and any(c.isalpha() for c in tok):
                stem = tok[:-1].lower()
                if ALPHA_ONLY_RE.match(stem):
                    if i < len(sent) - 1:
                        period_mid_counts[stem] += 1
                    else:
                        period_eos_counts[stem] += 1
            if tok == "." and i > 0:
                prev = sent[i - 1].lower()
                if ALPHA_ONLY_RE.match(prev):
                    if i < len(sent) - 1:
                        period_mid_counts[prev] += 1
                    else:
                        period_eos_counts[prev] += 1

            if i <= first_idx:
                continue
            if i > 0 and sent[i - 1] in {'"', "''", "``", ":", ";", "--", "-"}:
                continue
            if not WORD_RE.match(tok):
                continue

            low = tok.lower()
            raw_case[low][tok] += 1

            if tok.islower() and ALPHA_ONLY_RE.match(tok):
                raw_lower[low] += 1
                if 2 <= len(tok) <= 10:
                    word_types[low] += 1
            elif len(tok) >= 2 and tok.isupper() and ALPHA_ONLY_RE.match(tok):
                if 2 <= len(tok) <= 6:
                    acro_types[low] += 1

            if "'" in tok and low in VALID_CONTRACTIONS:
                stripped_low = tok.replace("'", "").lower()
                if stripped_low and ALPHA_ONLY_RE.match(stripped_low):
                    raw_case[stripped_low][tok] += 1

    for low, cnts in raw_case.items():
        for surf, cnt in cnts.items():
            case_counts[low][surf] += cnt * NLTK_PROSE_WEIGHT
            if surf == low and ALPHA_ONLY_RE.match(surf):
                lower_prose_counts[low] += cnt * NLTK_PROSE_WEIGHT
            if "'" in surf and (cnt / sum(cnts.values())) >= 0.40 and surf.replace("'", "").lower() == low:
                contraction_keys.add(low)

    for low, cnt in raw_lower.items():
        if cnt >= 2 and 2 <= len(low) <= 24:
            seed_lower_set.add(low)
            if low not in case_counts:
                case_counts[low][low] += cnt * NLTK_PROSE_WEIGHT
            lower_prose_counts[low] += cnt * NLTK_PROSE_WEIGHT

    return True


def load_nltk_seed(case_counts, lower_prose_counts, seed_lower_set, contraction_keys):
    lex_seed_count = 0
    lower_seed_count = 0
    if os.path.exists(SEED_LEXICON_PATH):
        with open(SEED_LEXICON_PATH, "r", encoding="utf-8") as f:
            for line in f:
                parts = line.strip().split("\t")
                if len(parts) < 3:
                    continue
                low, log_freq, var_str = parts[0], float(parts[1]), parts[2]
                lex_seed_count += 1
                tot = max(2.0, math.expm1(log_freq)) * NLTK_PROSE_WEIGHT
                for vp in var_str.split(","):
                    colon = vp.rfind(":")
                    if colon <= 0:
                        continue
                    surf = vp[:colon]
                    prob = float(vp[colon + 1:])
                    case_counts[low][surf] += tot * prob
                    if surf == low and ALPHA_ONLY_RE.match(surf):
                        lower_prose_counts[low] += tot * prob
                    if "'" in surf and prob >= 0.40 and surf.replace("'", "").lower() == low:
                        contraction_keys.add(low)

    if os.path.exists(SEED_LOWER_PATH):
        with open(SEED_LOWER_PATH, "r", encoding="utf-8") as f:
            for line in f:
                w = line.strip().split("\t")[0]
                if not w:
                    continue
                seed_lower_set.add(w)
                lower_seed_count += 1
                if w not in case_counts:
                    case_counts[w][w] += 3.0 * NLTK_PROSE_WEIGHT
                lower_prose_counts[w] += 3.0 * NLTK_PROSE_WEIGHT
    return lex_seed_count, lower_seed_count


def process_prose_text(raw_text, case_counts, lower_prose_counts, contraction_keys):
    full_text = URL_EMAIL_SLUG_RE.sub(" ", raw_text)
    for sent in re.split(r"(?<=[.!?:;])\s+|\n+", full_text.strip()):
        toks = PROSE_TOK_RE.findall(sent)
        if is_all_caps_headline(toks):
            continue
        for idx, tok in enumerate(toks):
            if idx == 0:
                continue
            low = tok.lower()
            w_deb = 0.05 if low in contraction_keys else 1.0
            case_counts[low][tok] += w_deb
            if tok.islower() and ALPHA_ONLY_RE.match(tok):
                lower_prose_counts[low] += w_deb
            if "'" in tok and low in VALID_CONTRACTIONS:
                case_counts[low.replace("'", "")][tok] += 1.0


def parse_debian_description_lines(lines_iter, case_counts, lower_prose_counts, contraction_keys):
    in_desc = False
    buf = []
    for line in lines_iter:
        if line.startswith("Description:") or line.startswith("Description-en:"):
            if in_desc and buf:
                process_prose_text("".join(buf), case_counts, lower_prose_counts, contraction_keys)
            in_desc = True
            buf = [line.split(":", 1)[1]]
        elif in_desc and line.startswith(" "):
            stripped_line = line.strip()
            if stripped_line == "." or stripped_line.startswith(("*", "-")):
                buf.append("\n" + stripped_line)
            else:
                buf.append(" " + stripped_line)
        else:
            if in_desc and buf:
                process_prose_text("".join(buf), case_counts, lower_prose_counts, contraction_keys)
                buf = []
            in_desc = False
    if in_desc and buf:
        process_prose_text("".join(buf), case_counts, lower_prose_counts, contraction_keys)


def load_debian_prose(case_counts, lower_prose_counts, contraction_keys):
    fetched_xz = os.path.join(UPSTREAM_CORPORA_DIR, "debian_translation_en.xz")
    if os.path.exists(fetched_xz) and os.path.getsize(fetched_xz) > 0:
        with lzma.open(fetched_xz, "rt", encoding="utf-8", errors="ignore") as f:
            parse_debian_description_lines(f, case_counts, lower_prose_counts, contraction_keys)
        return ("fetched_xz", 1)

    apt_files = sorted(glob.glob("/var/lib/apt/lists/*Translation-en"))
    for p in sorted(glob.glob("/var/lib/apt/lists/*Packages*")):
        if "deb.debian.org_debian_dists" not in os.path.basename(p):
            apt_files.append(p)

    for p in apt_files:
        with open(p, "r", encoding="utf-8", errors="ignore") as f:
            parse_debian_description_lines(f, case_counts, lower_prose_counts, contraction_keys)
    if apt_files:
        return ("apt_lists", len(apt_files))
    return ("missing", 0)


def load_homebrew_metadata(case_counts, lower_prose_counts, contraction_keys, seed_lower_set, aspell_low_set):
    formula_count = 0
    cask_count = 0
    formula_path = os.path.join(UPSTREAM_CORPORA_DIR, "homebrew_formula.json")
    if os.path.exists(formula_path):
        try:
            with open(formula_path, "r", encoding="utf-8", errors="ignore") as f:
                formulas = json.load(f)
            for item in formulas:
                if not isinstance(item, dict):
                    continue
                formula_count += 1
                desc = item.get("desc")
                if isinstance(desc, str) and desc:
                    process_prose_text(desc, case_counts, lower_prose_counts, contraction_keys)
                name = item.get("name")
                if isinstance(name, str) and ALPHA_ONLY_RE.match(name) and len(name) >= 5:
                    low = name.lower()
                    if (
                        low not in seed_lower_set
                        and low not in aspell_low_set
                        and low not in contraction_keys
                    ):
                        case_counts[low][name] += 1.0
        except Exception:
            pass

    cask_path = os.path.join(UPSTREAM_CORPORA_DIR, "homebrew_cask.json")
    if os.path.exists(cask_path):
        try:
            with open(cask_path, "r", encoding="utf-8", errors="ignore") as f:
                casks = json.load(f)
            for item in casks:
                if not isinstance(item, dict):
                    continue
                cask_count += 1
                desc = item.get("desc")
                if isinstance(desc, str) and desc:
                    process_prose_text(desc, case_counts, lower_prose_counts, contraction_keys)
                names = item.get("name")
                if isinstance(names, list):
                    for raw_name in names:
                        if not isinstance(raw_name, str):
                            continue
                        tok = raw_name.strip()
                        if (
                            " " not in tok
                            and len(tok) >= 4
                            and WORD_RE.match(tok)
                            and ALPHA_ONLY_RE.match(tok)
                            and tok[0].isupper()
                            and not tok.isupper()
                        ):
                            low = tok.lower()
                            if low in contraction_keys or tok.endswith(KOTLIN_IDENTIFIER_SUFFIXES):
                                continue
                            if is_camel_or_mixed(tok) or (low not in seed_lower_set and low not in aspell_low_set):
                                case_counts[low][tok] += 3.5
        except Exception:
            pass
    return formula_count, cask_count


def load_mozc_ut_english(case_counts, contraction_keys, seed_lower_set, aspell_low_set):
    ut_files = [
        os.path.join(UPSTREAM_CORPORA_DIR, "mozcdic-ut-jawiki.txt.bz2"),
        os.path.join(UPSTREAM_CORPORA_DIR, "mozcdic-ut-sudachidict.txt.bz2"),
    ]
    ut_file_count = 0
    for path in ut_files:
        if not os.path.exists(path):
            continue
        seen_surfs = set()
        try:
            with bz2.open(path, "rt", encoding="utf-8", errors="ignore") as f:
                for line in f:
                    parts = line.rstrip("\n").split("\t")
                    if len(parts) < 5:
                        continue
                    try:
                        cost = int(parts[3])
                    except ValueError:
                        continue
                    if cost > 8500:
                        continue
                    surf = parts[4].strip()
                    if (
                        len(surf) < 4
                        or len(surf) > 24
                        or surf.islower()
                        or surf.isupper()
                        or not WORD_RE.match(surf)
                        or not ALPHA_ONLY_RE.match(surf)
                    ):
                        continue
                    if surf in seen_surfs:
                        continue
                    seen_surfs.add(surf)
                    low = surf.lower()
                    if low in contraction_keys or surf.endswith(KOTLIN_IDENTIFIER_SUFFIXES):
                        continue
                    if is_camel_or_mixed(surf):
                        case_counts[low][surf] += 2.0
                    elif surf[0].isupper() and low not in seed_lower_set and low not in aspell_low_set:
                        case_counts[low][surf] += 1.5
            ut_file_count += 1
        except Exception:
            pass
    return ut_file_count


def load_gguf_and_docs(case_counts, contraction_keys):
    gguf_files, gguf_source_kind = resolve_gguf_files()
    gguf_surf_files = Counter()
    for path in gguf_files:
        seen = set()
        for t in read_gguf_tokens(path):
            if t.startswith("\u2581") or t.startswith("\u0120"):
                w = t[1:]
                if WORD_RE.match(w) and w not in seen:
                    seen.add(w)
                    gguf_surf_files[w] += 1

    for w, cnt in gguf_surf_files.items():
        if cnt < 3:
            continue
        low = w.lower()
        if low in contraction_keys:
            continue
        if is_camel_or_mixed(w):
            case_counts[low][w] += cnt * 0.5
        elif low not in case_counts and w.islower():
            case_counts[low][low] += cnt * 0.5

    docs_files = sorted(glob.glob(DOCS_GLOB))
    docs_mixed = Counter()
    for path in docs_files:
        with open(path, "r", encoding="utf-8", errors="ignore") as f:
            txt = CODE_AND_QUOTES_RE.sub(" ", f.read())
        for sent in re.split(r"(?<=[.!?])\s+|\n", txt):
            if sent.lstrip().startswith("|"):
                continue
            toks = DOCS_TOK_RE.findall(sent)
            for idx, tok in enumerate(toks):
                if idx == 0:
                    continue
                if tok[0].isupper() and is_camel_or_mixed(tok) and not tok.isupper():
                    if not tok.endswith(KOTLIN_IDENTIFIER_SUFFIXES):
                        docs_mixed[tok] += 1

    for tok, cnt in docs_mixed.items():
        if cnt >= 3:
            low = tok.lower()
            if low not in contraction_keys:
                case_counts[low][tok] += min(cnt * 0.5, 5.0)
    return len(gguf_files), gguf_source_kind, len(docs_files)


def load_mozc_oss_english(case_counts, contraction_keys):
    mozc_files, mozc_source_kind = resolve_mozc_oss_files()
    for p in mozc_files:
        with open(p, "r", encoding="utf-8", errors="ignore") as f:
            for line in f:
                parts = line.rstrip("\n").split("\t")
                if len(parts) >= 5:
                    surf = parts[4].strip()
                    if WORD_RE.match(surf) and not surf.islower():
                        low = surf.lower()
                        if low not in contraction_keys:
                            case_counts[low][surf] += 2.0
    return len(mozc_files), mozc_source_kind


def load_futo_and_aspell(case_counts, lower_prose_counts, seed_lower_set):
    futo_word_count = 0
    if os.path.exists(FUTO_VOCAB_PATH):
        with open(FUTO_VOCAB_PATH, "r", encoding="utf-8") as f:
            for rank, line in enumerate(f):
                w = line.strip()
                if not w or not WORD_RE.match(w):
                    continue
                futo_word_count += 1
                pseudo_count = max(1.0, 1500.0 / (rank + 10))
                low = w.lower()
                if w[0].isupper() or ("'" in w and low in VALID_CONTRACTIONS):
                    case_counts[low][w] += pseudo_count
                    if "'" in w and low in VALID_CONTRACTIONS:
                        stripped_low = w.replace("'", "").lower()
                        if stripped_low and ALPHA_ONLY_RE.match(stripped_low):
                            case_counts[stripped_low][w] += min(pseudo_count, 5.0)
                elif low not in case_counts:
                    case_counts[low][low] += pseudo_count
                elif low in seed_lower_set:
                    existing = case_counts[low]
                    non_low = sum(c for s, c in existing.items() if s != low)
                    if existing[low] >= non_low:
                        case_counts[low][low] += pseudo_count

    aspell_low_set = set()
    aspell_word_count = 0
    try:
        out = subprocess.check_output(["aspell", "-d", "en_US", "dump", "master"], text=True)
        for line in out.splitlines():
            w = line.strip()
            if not w or not WORD_RE.match(w):
                continue
            aspell_word_count += 1
            if w.endswith("'s") and w.lower() not in VALID_CONTRACTIONS:
                continue
            low = w.lower()
            if w.islower() and ALPHA_ONLY_RE.match(w):
                aspell_low_set.add(w)
                if low not in case_counts:
                    case_counts[low][w] += 3.0
                lower_prose_counts[w] += 3.0
            elif w[0].isupper() and not w.isupper() and low not in case_counts:
                case_counts[low][w] += 2.0
    except Exception:
        pass
    return aspell_low_set, futo_word_count, aspell_word_count


def write_nltk_derived_auxiliary_models(acro_types, word_types, period_mid_counts, period_eos_counts):
    def train_char_bigram(type_counts, alpha=0.5):
        bg = defaultdict(float)
        uni = defaultdict(float)
        for w in type_counts:
            s = "^" + w + "$"
            for a, b in zip(s, s[1:]):
                bg[(a, b)] += 1.0
                uni[a] += 1.0
        vocab_size = 27
        probs = {}
        for a in "^abcdefghijklmnopqrstuvwxyz":
            denom = uni[a] + alpha * vocab_size
            for b in "abcdefghijklmnopqrstuvwxyz$":
                probs[(a, b)] = math.log((bg[(a, b)] + alpha) / denom)
        return probs

    p_acro = train_char_bigram({w: c for w, c in acro_types.items() if c >= 2})
    p_word = train_char_bigram({w: c for w, c in word_types.items() if c >= 3})

    char_lm_path = os.path.join(OUT_DIR, "english_acro_char_lm.tsv")
    with open(char_lm_path, "w", encoding="utf-8") as f:
        for a in "^abcdefghijklmnopqrstuvwxyz":
            for b in "abcdefghijklmnopqrstuvwxyz$":
                llr = p_acro[(a, b)] - p_word[(a, b)]
                f.write(f"{a}{b}\t{llr:.4f}\n")

    abbrev_path = os.path.join(OUT_DIR, "english_abbrev_eos.tsv")
    abbrev_entries = 0
    with open(abbrev_path, "w", encoding="utf-8") as f:
        all_stems = set(period_mid_counts.keys()) | set(period_eos_counts.keys())
        for stem in sorted(all_stems):
            if len(stem) > 8:
                continue
            mid = period_mid_counts[stem]
            eos = period_eos_counts[stem]
            tot = mid + eos
            if tot >= 15 and mid > eos:
                p_eos = (eos + 0.5) / (tot + 1.0)
                if p_eos < 0.20:
                    f.write(f"{stem}\t{p_eos:.4f}\t{tot}\n")
                    abbrev_entries += 1

    print(f"Regenerated english_acro_char_lm.tsv ({os.path.getsize(char_lm_path)} bytes)")
    print(f"Regenerated english_abbrev_eos.tsv: {abbrev_entries} entries ({os.path.getsize(abbrev_path)} bytes)")


def main():
    parser = argparse.ArgumentParser(description="Build corpus-derived English case and spelling lexicons")
    parser.add_argument(
        "--strict",
        action="store_true",
        help="Fail non-zero before writing outputs if any required corpus tier is missing or incomplete",
    )
    args = parser.parse_args()

    os.makedirs(OUT_DIR, exist_ok=True)
    os.makedirs(os.path.dirname(SPELL_VOCAB_PATH), exist_ok=True)

    case_counts = defaultdict(Counter)
    lower_prose_counts = Counter()
    seed_lower_set = set()
    contraction_keys = set()

    acro_types = Counter()
    word_types = Counter()
    period_mid_counts = Counter()
    period_eos_counts = Counter()

    used_live_nltk = load_nltk_live(
        case_counts, lower_prose_counts, seed_lower_set, contraction_keys,
        acro_types, word_types, period_mid_counts, period_eos_counts
    )
    nltk_lex_seed = 0
    nltk_lower_seed = 0
    if not used_live_nltk:
        nltk_lex_seed, nltk_lower_seed = load_nltk_seed(
            case_counts, lower_prose_counts, seed_lower_set, contraction_keys
        )

    debian_source, debian_files = load_debian_prose(case_counts, lower_prose_counts, contraction_keys)
    gguf_files, gguf_source, docs_files = load_gguf_and_docs(case_counts, contraction_keys)
    mozc_oss_files, mozc_oss_source = load_mozc_oss_english(case_counts, contraction_keys)
    aspell_low_set, futo_words, aspell_words = load_futo_and_aspell(
        case_counts, lower_prose_counts, seed_lower_set
    )
    homebrew_formulas, homebrew_casks = load_homebrew_metadata(
        case_counts, lower_prose_counts, contraction_keys, seed_lower_set, aspell_low_set
    )
    mozc_ut_files = load_mozc_ut_english(case_counts, contraction_keys, seed_lower_set, aspell_low_set)

    stats = {
        "used_live_nltk": used_live_nltk,
        "nltk_lex_seed": nltk_lex_seed,
        "nltk_lower_seed": nltk_lower_seed,
        "futo_words": futo_words,
        "aspell_words": aspell_words,
        "debian_source": debian_source,
        "debian_files": debian_files,
        "homebrew_formulas": homebrew_formulas,
        "homebrew_casks": homebrew_casks,
        "mozc_oss_files": mozc_oss_files,
        "mozc_oss_source": mozc_oss_source,
        "mozc_ut_files": mozc_ut_files,
        "gguf_files": gguf_files,
        "gguf_source": gguf_source,
        "docs_files": docs_files,
    }
    print("[SOURCES] Tier 1 NLTK:     " + ("live" if used_live_nltk else f"seed (lex={nltk_lex_seed}, lower={nltk_lower_seed})"))
    print(f"[SOURCES] Tier 1 FUTO/Asp: futo={futo_words}, aspell={aspell_words}")
    print(f"[SOURCES] Tier 2A Debian:  source={debian_source}, files={debian_files}")
    print(f"[SOURCES] Tier 2B Homebrw: formulas={homebrew_formulas}, casks={homebrew_casks}")
    print(f"[SOURCES] Tier 3A MozcOSS: source={mozc_oss_source}, files={mozc_oss_files}")
    print(f"[SOURCES] Tier 3B Mozc-UT: files={mozc_ut_files}")
    print(f"[SOURCES] Tier 4 GGUF:     source={gguf_source}, files={gguf_files}")
    print(f"[SOURCES] Tier 5 Docs:     files={docs_files}")

    if args.strict:
        strict_failures = validate_strict_sources(stats)
        if strict_failures:
            sys.stderr.write("Strict source validation failed:\n")
            for msg in strict_failures:
                sys.stderr.write(f"  - {msg}\n")
            sys.exit(1)

    lexicon_path = os.path.join(OUT_DIR, "english_case_lexicon.tsv")
    lower_vocab_path = os.path.join(OUT_DIR, "english_lower_vocab.txt")

    lower_candidates = []
    lexicon_candidates = []
    unified_vocab = []

    for low in sorted(case_counts.keys()):
        if len(low) > 28:
            continue
        if low.endswith("'s") and low not in VALID_CONTRACTIONS:
            continue

        counts = case_counts[low]
        total = sum(counts.values())
        if total < 3.0:
            continue

        log_freq = math.log1p(total)
        low_cnt = counts.get(low, 0.0)
        lp_cnt = lower_prose_counts.get(low, 0.0)

        if ALPHA_ONLY_RE.match(low) and 2 <= len(low) <= 24:
            in_general_lower = (low in seed_lower_set) or (low in aspell_low_set)
            if (low_cnt / total >= 0.65 and (in_general_lower or lp_cnt >= 10.0)) or (
                low in seed_lower_set and low in aspell_low_set and low_cnt / total >= 0.20
            ):
                lower_candidates.append((total, low, log_freq))

        variants = []
        has_non_lower = False
        for surf, cnt in counts.most_common(4):
            prob = cnt / total
            if prob >= 0.03:
                variants.append((surf, prob))
                if surf != low:
                    has_non_lower = True

        if has_non_lower:
            v_sum = sum(p for _, p in variants)
            var_str = ",".join(f"{s}:{p / v_sum:.4f}" for s, p in variants)
            lexicon_candidates.append((total, low, log_freq, var_str))

        top_surf = counts.most_common(1)[0][0]
        # Exclude apostrophe-stripped contraction aliases (e.g., dont -> don't stays in lexicon only)
        if top_surf.lower() == low:
            unified_vocab.append((total, top_surf))

    if len(lexicon_candidates) > MAX_CASE_LEXICON_ENTRIES:
        lexicon_candidates.sort(key=lambda item: (-item[0], item[1]))
        lexicon_candidates = lexicon_candidates[:MAX_CASE_LEXICON_ENTRIES]
    lexicon_candidates.sort(key=lambda item: item[1])

    if len(lower_candidates) > MAX_LOWER_VOCAB_ENTRIES:
        lower_candidates.sort(key=lambda item: (-item[0], item[1]))
        lower_candidates = lower_candidates[:MAX_LOWER_VOCAB_ENTRIES]
    lower_candidates.sort(key=lambda item: item[1])

    with open(lexicon_path, "w", encoding="utf-8") as f_lex:
        for _, low, log_freq, var_str in lexicon_candidates:
            f_lex.write(f"{low}\t{log_freq:.3f}\t{var_str}\n")

    with open(lower_vocab_path, "w", encoding="utf-8") as f_low:
        for _, low, log_freq in lower_candidates:
            f_low.write(f"{low}\t{log_freq:.3f}\n")

    lex_entries = len(lexicon_candidates)
    lower_entries = len(lower_candidates)

    unified_vocab.sort(key=lambda item: (-item[0], item[1]))
    seen_spell_lower = set()
    spell_count = 0
    with open(SPELL_VOCAB_PATH, "w", encoding="utf-8") as f_spell:
        for _, surf in unified_vocab:
            if spell_count >= MAX_SPELL_VOCAB_ENTRIES:
                break
            low = surf.lower()
            if len(low) < 2 and low not in ("a", "i"):
                continue
            if low in seen_spell_lower:
                continue
            seen_spell_lower.add(low)
            f_spell.write(f"{surf}\n")
            spell_count += 1

    if used_live_nltk:
        write_nltk_derived_auxiliary_models(acro_types, word_types, period_mid_counts, period_eos_counts)

    print(f"Generated english_case_lexicon.tsv: {lex_entries} entries ({os.path.getsize(lexicon_path)} bytes)")
    print(f"Generated english_lower_vocab.txt:  {lower_entries} entries ({os.path.getsize(lower_vocab_path)} bytes)")
    print(f"Generated english_spelling/vocab.txt: {spell_count} entries ({os.path.getsize(SPELL_VOCAB_PATH)} bytes)")


if __name__ == "__main__":
    main()
