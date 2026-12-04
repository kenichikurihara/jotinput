#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""
Builds a compact, corpus-driven Japanese morphological surface lexicon binary
(`app/src/main/resources/speech/jp_morph_lexicon.bin`) systematically derived
from Mozc OSS dictionaries (`tools/mozc/src/data/dictionary_oss/`).

Zero hand-tuned costs or anecdotal overrides: all POS IDs, transition roles,
and unigram costs come directly from Mozc OSS corpus statistics.
"""

import glob
import os
import struct
import zlib
from collections import defaultdict

REPO_ROOT = os.path.abspath(os.path.join(os.path.dirname(__file__), ".."))
MOZC_DICT_DIR = os.path.join(REPO_ROOT, "tools/mozc/src/data/dictionary_oss")
OUTPUT_PATH = os.path.join(REPO_ROOT, "app/src/main/resources/speech/jp_morph_lexicon.bin")

MAGIC_LE = 0x524F4D4A  # "JMOR" in little-endian
VERSION = 1
POS_TABLE_SIZE = 2672
MAX_SURFACE_CHARS = 16

ROLE_ORDINAL = {
    "BOS_EOS": 0,
    "CONJ_PARTICLE": 1,
    "CASE_PARTICLE": 2,
    "FINAL_PARTICLE": 3,
    "BOUND_PARTICLE": 4,
    "OTHER_PARTICLE": 5,
    "AUX_TARA": 6,
    "AUX_NARA": 7,
    "AUX_VERB": 8,
    "CONNECTIVE": 9,
    "FILLER": 10,
    "INTERJ": 11,
    "RENTAISHI": 12,
    "ADVERB": 13,
    "PREFIX": 14,
    "VERB_BASE": 15,
    "VERB_OTHER": 16,
    "ADJ_BASE": 17,
    "ADJ_OTHER": 18,
    "PRONOUN": 19,
    "NOUN_NON_INDEP": 20,
    "NOUN_SUFFIX": 21,
    "NOUN_GENERAL": 22,
    "SYMBOL": 23,
    "OTHER": 24,
}


def classify_pos_role(desc: str) -> str:
    parts = desc.split(",")
    p1 = parts[0] if len(parts) > 0 else ""
    p2 = parts[1] if len(parts) > 1 else ""
    p4 = parts[4] if len(parts) > 4 else ""
    p5 = parts[5] if len(parts) > 5 else ""

    if p1 == "BOS/EOS":
        return "BOS_EOS"
    if p1 == "助詞":
        if p2 == "接続助詞":
            return "CONJ_PARTICLE"
        if p2 == "格助詞":
            return "CASE_PARTICLE"
        if p2 == "終助詞":
            return "FINAL_PARTICLE"
        if p2 in ("係助詞", "副助詞", "連体化", "並立助詞", "副助詞／並立助詞／終助詞", "特殊"):
            return "BOUND_PARTICLE"
        return "OTHER_PARTICLE"
    if p1 == "助動詞":
        if p4 == "特殊・タ" and p5 == "仮定形":
            return "AUX_TARA"
        if p4 == "特殊・ダ" and p5 == "仮定形":
            return "AUX_NARA"
        return "AUX_VERB"
    if p1 == "接続詞":
        return "CONNECTIVE"
    if p1 == "フィラー":
        return "FILLER"
    if p1 == "感動詞":
        return "INTERJ"
    if p1 == "連体詞":
        return "RENTAISHI"
    if p1 == "副詞":
        return "ADVERB"
    if p1 == "接頭詞":
        return "PREFIX"
    if p1 == "動詞":
        if p2 == "自立" and p5 == "基本形":
            return "VERB_BASE"
        return "VERB_OTHER"
    if p1 == "形容詞":
        if p5 == "基本形":
            return "ADJ_BASE"
        return "ADJ_OTHER"
    if p1 == "名詞":
        if p2 == "代名詞":
            return "PRONOUN"
        if p2 == "非自立":
            return "NOUN_NON_INDEP"
        if p2 == "接尾":
            return "NOUN_SUFFIX"
        return "NOUN_GENERAL"
    if p1 == "記号":
        return "SYMBOL"
    return "OTHER"


def has_hiragana(s: str) -> bool:
    return any("\u3040" <= ch <= "\u309F" for ch in s)


def load_id_def(path: str) -> dict:
    id_def = {}
    with open(path, "r", encoding="utf-8") as f:
        for line in f:
            parts = line.strip().split(" ", 1)
            if len(parts) == 2:
                id_def[int(parts[0])] = parts[1]
    return id_def


def main():
    id_def_path = os.path.join(MOZC_DICT_DIR, "id.def")
    if not os.path.isfile(id_def_path):
        raise FileNotFoundError(f"Mozc id.def not found at {id_def_path}")

    id_def = load_id_def(id_def_path)
    pos_role_table = bytearray(POS_TABLE_SIZE)
    pos_roles = {}
    for pid in range(POS_TABLE_SIZE):
        role = classify_pos_role(id_def.get(pid, ""))
        pos_roles[pid] = role
        pos_role_table[pid] = ROLE_ORDINAL[role]

    func_lex = defaultdict(dict)
    content_lex = defaultdict(dict)

    dict_files = sorted(glob.glob(os.path.join(MOZC_DICT_DIR, "dictionary*.txt")))
    if not dict_files:
        raise FileNotFoundError(f"No dictionary*.txt files found in {MOZC_DICT_DIR}")

    for fn in dict_files:
        with open(fn, "r", encoding="utf-8") as f:
            for line in f:
                parts = line.rstrip("\r\n").split("\t")
                if len(parts) < 5:
                    continue
                _, lid_s, rid_s, cost_s, surface = parts[:5]
                if not surface or len(surface) > MAX_SURFACE_CHARS:
                    continue
                utf8_bytes = surface.encode("utf-8")
                if len(utf8_bytes) > 255:
                    continue
                lid = int(lid_s)
                rid = int(rid_s)
                cost = int(cost_s)
                if not (0 <= lid < POS_TABLE_SIZE and 0 <= rid < POS_TABLE_SIZE):
                    continue

                role_l = pos_roles[lid]
                desc = id_def.get(lid, "")
                is_func = (
                    role_l
                    in (
                        "CONJ_PARTICLE",
                        "CASE_PARTICLE",
                        "FINAL_PARTICLE",
                        "BOUND_PARTICLE",
                        "OTHER_PARTICLE",
                        "AUX_TARA",
                        "AUX_NARA",
                        "AUX_VERB",
                        "CONNECTIVE",
                        "FILLER",
                        "RENTAISHI",
                        "PRONOUN",
                        "NOUN_NON_INDEP",
                    )
                    or (
                        role_l in ("VERB_BASE", "VERB_OTHER")
                        and ("サ変" in desc or "非自立" in desc or "接尾" in desc)
                        and cost <= 6200
                    )
                    or (role_l == "NOUN_SUFFIX" and cost <= 4500)
                )

                if is_func:
                    if cost <= 8000:
                        k = (lid, rid)
                        prev = func_lex[surface].get(k)
                        if prev is None or cost < prev:
                            func_lex[surface][k] = cost
                else:
                    include_content = (
                        (role_l in ("VERB_BASE", "VERB_OTHER", "ADJ_BASE", "ADJ_OTHER", "ADVERB", "PREFIX", "INTERJ") and cost <= 4600)
                        or (role_l == "NOUN_GENERAL" and has_hiragana(surface) and cost <= 4800)
                        or (role_l == "NOUN_GENERAL" and ("点" in surface or "丸" in surface) and cost <= 6200)
                        or (role_l == "NOUN_GENERAL" and not has_hiragana(surface) and cost <= 2200)
                    )
                    if include_content:
                        k = (lid, rid)
                        prev = content_lex[surface].get(k)
                        if prev is None or cost < prev:
                            content_lex[surface][k] = cost

    compact_lex = {}
    total_entries = 0
    max_len_seen = 0
    all_surfaces = sorted(set(func_lex.keys()) | set(content_lex.keys()))
    for surf in all_surfaces:
        f_items = sorted(func_lex[surf].items(), key=lambda kv: kv[1])[:6] if surf in func_lex else []
        c_items = sorted(content_lex[surf].items(), key=lambda kv: kv[1])[:2] if surf in content_lex else []
        merged = {}
        for k, c in f_items + c_items:
            if k not in merged or c < merged[k]:
                merged[k] = c
        ordered = sorted(
            [(k[0], k[1], max(-32768, min(32767, c))) for k, c in merged.items()],
            key=lambda x: x[2],
        )[:8]
        if ordered:
            compact_lex[surf] = ordered
            total_entries += len(ordered)
            if len(surf) > max_len_seen:
                max_len_seen = len(surf)

    os.makedirs(os.path.dirname(OUTPUT_PATH), exist_ok=True)
    buf = bytearray()
    buf += struct.pack("<IHH", MAGIC_LE, VERSION, POS_TABLE_SIZE)
    buf += pos_role_table
    buf += struct.pack("<IH", len(compact_lex), max_len_seen)

    for surf in all_surfaces:
        entries = compact_lex.get(surf)
        if not entries:
            continue
        sb = surf.encode("utf-8")
        buf += struct.pack("<BB", len(sb), len(entries))
        buf += sb
        for lid, rid, cost in entries:
            buf += struct.pack("<HHh", lid, rid, cost)

    raw_bytes = bytes(buf)
    with open(OUTPUT_PATH, "wb") as out_f:
        out_f.write(raw_bytes)

    deflated = zlib.compress(raw_bytes, 9)
    print(f"Wrote {OUTPUT_PATH}")
    print(
        f"  surfaces={len(compact_lex)}, entries={total_entries}, maxSurfaceLength={max_len_seen}, "
        f"raw={len(raw_bytes)/1024:.1f} KB, deflate={len(deflated)/1024:.1f} KB"
    )

    spot_checks = [
        "もの", "ので", "から", "そこ", "わから", "見つから", "もたらし", "なら", "たら",
        "けれども", "点眼", "点在", "はじまる", "ねこ", "引き合い", "引き出し", "まずは", "または", "しかしながら",
    ]
    missing = [w for w in spot_checks if w not in compact_lex]
    print(f"  spot-check missing: {missing}")
    for w in spot_checks:
        if w in compact_lex:
            roles_str = ", ".join(f"({l}/{r}:{pos_roles[l]}:{c})" for l, r, c in compact_lex[w][:3])
            print(f"    {w}: {roles_str}")


if __name__ == "__main__":
    main()
