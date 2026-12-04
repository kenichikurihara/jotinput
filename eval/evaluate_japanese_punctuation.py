#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""
Quantitative evaluation benchmark comparing JotInput's legacy regex punctuation engine
against the new Mozc Surface Viterbi + DMN JapanesePunctuationEngine across:
  1. `eval/japanese_punctuation_eval_dataset.json` (166 targeted diagnostic & positive cases)
  2. `eval/dataset.json` (1,000 natural Japanese sentences)
  3. `tools/eval_dataset_10000.jsonl` (7,501 unique real Japanese corpus texts)

Writes summary metrics to `eval/japanese_punctuation_eval_results.json`.
"""

import json
import os
import re
import struct
import time
from collections import Counter

REPO_ROOT = os.path.abspath(os.path.join(os.path.dirname(__file__), ".."))
LEXICON_PATH = os.path.join(REPO_ROOT, "app/src/main/resources/speech/jp_morph_lexicon.bin")
CONN_PATH = os.path.join(REPO_ROOT, "app/src/main/assets/mozc/connection_data.bin")
DIAG_DATASET_PATH = os.path.join(REPO_ROOT, "eval/japanese_punctuation_eval_dataset.json")
EVAL_1000_PATH = os.path.join(REPO_ROOT, "eval/dataset.json")
EVAL_10000_PATH = os.path.join(REPO_ROOT, "tools/eval_dataset_10000.jsonl")
RESULTS_OUT_PATH = os.path.join(REPO_ROOT, "eval/japanese_punctuation_eval_results.json")

ROLES = [
    "BOS_EOS", "CONJ_PARTICLE", "CASE_PARTICLE", "FINAL_PARTICLE", "BOUND_PARTICLE",
    "OTHER_PARTICLE", "AUX_TARA", "AUX_NARA", "AUX_VERB", "CONNECTIVE", "FILLER",
    "INTERJ", "RENTAISHI", "ADVERB", "PREFIX", "VERB_BASE", "VERB_OTHER",
    "ADJ_BASE", "ADJ_OTHER", "PRONOUN", "NOUN_NON_INDEP", "NOUN_SUFFIX",
    "NOUN_GENERAL", "SYMBOL", "OTHER",
]

PRESERVED_WORDS = [
    "てんき", "天気", "てんねん", "天然", "てんさい", "天才", "てんぼう", "展望",
    "てんとう", "点灯", "てんかい", "展開", "てんすう", "点数", "てんち", "天地",
    "てんけん", "点検", "てんぷ", "添付", "てんぽ", "店舗", "てんかん", "転換",
    "てんし", "天使", "てんごく", "天国", "てんぷら", "天ぷら", "てんどん", "天丼",
    "じてんしゃ", "自転車", "うんてん", "運転", "まんてん", "満点", "こうさてん", "交差点",
    "きってん", "起点", "しゅうてん", "終点", "じゅうてん", "重点", "ろんてん", "論点",
    "かんてん", "観点", "してん", "視点", "しょうてん", "焦点", "けってん", "欠点",
    "りてん", "利点", "とくてん", "得点", "さいてん", "採点", "げんてん", "原点", "減点",
    "まるで", "まるごと", "丸ごと", "まるい", "丸い", "まるみ", "丸み", "まるまる",
    "日の丸", "丸投げ", "丸出し", "丸焼き", "丸太", "丸一日", "丸見え", "丸腰", "丸刈り",
    "弾丸", "一丸", "本丸", "丸文字",
    "ですから", "ですので", "ですが", "ですし", "ますます", "益々", "ますと",
]

CLAUSE_START_CONNECTIVES = {
    "しかし", "しかしながら", "そして", "また", "ただし", "そのため", "したがって",
    "ですから", "ですが", "ですので", "さらに", "ちなみに", "ところで", "さて",
    "まず", "次に", "最後に", "実は", "もちろん", "幸い", "あいにく", "例えば",
    "はい", "いいえ", "ええ",
}
TWO_TOKEN_CONNECTIVES = {"そのため", "ですから", "ですが", "ですので", "ところで", "最後に", "次に", "実は"}
CONJ_TRIGGER_SURFACES = ("ので", "から", "けど", "けれど", "けれども", "のに")
CONJ_TRIGGER_RIDS = {359, 330, 334, 336, 337, 360}
COND_TRIGGER_RIDS = {140, 141, 162}
PREDICATE_OR_AUX_LEFT_ROLES = {"VERB_BASE", "VERB_OTHER", "ADJ_BASE", "ADJ_OTHER", "AUX_VERB"}
BOUND_RIGHT_ROLES = {"CONJ_PARTICLE", "CASE_PARTICLE", "BOUND_PARTICLE", "OTHER_PARTICLE", "AUX_VERB", "AUX_TARA", "AUX_NARA", "SYMBOL"}
ALWAYS_BOUND_FINAL_PARTICLES = {"なあ", "なぁ", "ねえ", "ねぇ", "よね", "かな", "かしら"}
TIGHT_MODAL_COMPLEMENTS = {"いい", "よい", "良い", "どう", "どうしよ", "どうしよう", "どうする", "どうなる", "だめ", "ダメ", "ともかく", "まだしも", "みたい", "らしい"}
SARANI_IDIOMS = {"言え", "いえ", "言う", "いう"}
PURPOSE_NONI_EXEMPT_VERBS = {"いる", "ある", "できる", "おる"}
SPOKEN_KANJI_BLOCKED_LEFT = {"RENTAISHI", "ADJ_BASE", "ADJ_OTHER", "VERB_BASE", "PREFIX", "NOUN_GENERAL"}
SPOKEN_KANJI_BLOCKED_RIGHT = {"CASE_PARTICLE", "BOUND_PARTICLE", "AUX_VERB", "NOUN_SUFFIX"}
SPOKEN_HIRA_BLOCKED_LEFT = {"ADJ_OTHER", "PREFIX", "RENTAISHI"}


def load_analyzer():
    with open(LEXICON_PATH, "rb") as f:
        data = f.read()
    off = 8
    roles_idx = list(data[off : off + 2672])
    off += 2672
    surf_cnt, max_len = struct.unpack_from("<IH", data, off)
    off += 6
    lex = {}
    for _ in range(surf_cnt):
        slen, ecnt = struct.unpack_from("<BB", data, off)
        off += 2
        s = data[off : off + slen].decode("utf-8")
        off += slen
        lex[s] = [struct.unpack_from("<HHh", data, off + 6 * k) for k in range(ecnt)]
        off += 6 * ecnt
    with open(CONN_PATH, "rb") as f:
        f.read(4)
        ms = struct.unpack("<H", f.read(2))[0]
        conn = struct.unpack(f"<{ms * ms}h", f.read(ms * ms * 2))
    return lex, roles_idx, max_len, conn, ms


LEX, ROLES_IDX, MAX_LEN, CONN, MAT_SIZE = load_analyzer()


def is_kanji(c):
    return "\u4e00" <= c <= "\u9fff" or "\u3400" <= c <= "\u4dbf" or c == "々"


def is_kata(c):
    return "\u30a0" <= c <= "\u30ff" or c == "ー"


def is_alnum(c):
    return c.isalnum() and (c.isascii() or "０" <= c <= "９" or "ａ" <= c <= "ｚ" or "Ａ" <= c <= "Ｚ")


def viterbi_tokenize(text):
    if not text:
        return []
    n = len(text)
    nodes = [[] for _ in range(n + 1)]
    nodes[0].append((-1, 0, "", 0, 0, 0, None))
    for i in range(n):
        if not nodes[i]:
            continue
        matched = False
        for j in range(i + 1, min(n, i + MAX_LEN) + 1):
            sub = text[i:j]
            ents = LEX.get(sub)
            if ents:
                matched = True
                for lid, rid, wc in ents:
                    bt, bp = 10**12, None
                    for p in nodes[i]:
                        t = p[5] + CONN[p[4] * MAT_SIZE + lid] + wc
                        if t < bt:
                            bt, bp = t, p
                    nodes[j].append((i, j, sub, lid, rid, bt, bp))
        c = text[i]
        unk = []
        if is_kanji(c):
            k = i
            while k < n and k - i < 8 and is_kanji(text[k]):
                k += 1
                unk.append((k, 1851, 7000 + (k - i) * 250))
        elif is_kata(c):
            k = i + 1
            while k < n and is_kata(text[k]):
                k += 1
            unk.append((k, 1851, 6000))
        elif is_alnum(c):
            k = i + 1
            while k < n and is_alnum(text[k]):
                k += 1
            unk.append((k, 1851, 6000))
        if not matched or not unk:
            pid = 2652 if c in "。！？\n.!?" else 2658 if c in "、，," else 2655 if c in "」』）】)" else 2656 if c in "「『（【(" else 2644 if c in "…〜～・ 　" else 1851
            unk.append((i + 1, pid, 10500))
        for j, pid, wc in unk:
            sub = text[i:j]
            bt, bp = 10**12, None
            for p in nodes[i]:
                t = p[5] + CONN[p[4] * MAT_SIZE + pid] + wc
                if t < bt:
                    bt, bp = t, p
            nodes[j].append((i, j, sub, pid, pid, bt, bp))
    bt, bp = 10**12, None
    for p in nodes[n]:
        t = p[5] + CONN[p[4] * MAT_SIZE + 0]
        if t < bt:
            bt, bp = t, p
    res = []
    cur = bp
    while cur and cur[0] >= 0:
        res.append((cur[0], cur[1], cur[2], cur[3], cur[4], ROLES[ROLES_IDX[cur[3]]], ROLES[ROLES_IDX[cur[4]]]))
        cur = cur[6]
    res.reverse()
    return res


def stage0_canonicalize(text):
    res = text.replace("，", "、").replace("．", "。")
    res = re.sub(r"(?<=\d),(?=\d)", "\uE102", res)
    res = re.sub(r"(?<=\d)\.(?=\d)", "\uE103", res)
    res = re.sub(r"\.{2,}", "…", res)
    res = res.replace(",", "、").replace(".", "。")
    res = res.replace("\uE102", ",").replace("\uE103", ".")
    res = res.replace("?", "？").replace("!", "！")
    res = re.sub(r"(?<=[\u3040-\u309F\u30A0-\u30FF\u4E00-\u9FFF])\s+(?=[\u3040-\u309F\u30A0-\u30FF\u4E00-\u9FFF])", "", res)
    return res


def stage3_periods(res):
    lookahead = r"(?=(?:しかし|そして|また|ただし|そのため|したがって|ですから|ですが|さらに|ちなみに|ところで|さて|まず|次に|最後に|実は|もちろん|明日|今日|昨日|私|僕|今|これから|今後|それでは|では|\s|$))"
    res = re.sub(r"([でま]す|[でま]した|[でま]せん|ましょう|でしょう|である|であった|ください|してください|お願いします|お願いいたします)(?![、。！？\n])" + lookahead, r"\1。", res)
    res = re.sub(r"([でま]す(?:ね|よ|よね)|[だ好楽]よ|[だ好]ね|ですよね|かな|なあ)(?![、。！？\n])" + lookahead, r"\1。", res)
    res = re.sub(r"(お疲れ様でした|お疲れ様です|ありがとうございます|ありがとうございました|よろしくお願い[い致]します|宜しくお願いします|よろしくおねがいします|こんにちは|こんばんは|おはようございます|失礼します|失礼しました)(?![、。！？\n])" + lookahead, r"\1。", res)
    return res


def stage5_cleanup(res):
    res = re.sub(r"、+", "、", res)
    res = re.sub(r"。+", "。", res)
    res = res.replace("、。", "。").replace("。、", "。").replace("？。", "？").replace("！。", "！").replace("、\n", "\n")
    res = re.sub(r"。\n+", "。\n", res)
    res = re.sub(r"\n+", "\n", res)
    res = re.sub(r"\s+([、。！？\n])", r"\1", res)
    res = re.sub(r"([、。！？\n])\s+", r"\1", res)
    return res


def format_baseline(text):
    if not text.strip():
        return text
    res = stage0_canonicalize(text.strip())
    masks = []
    for i, w in enumerate(PRESERVED_WORDS):
        if w in res:
            ph = f"\uE100_{i}_\uE101"
            masks.append((ph, w))
            res = res.replace(w, ph)
    res = re.sub(r"\s*(?:かいぎょう|改行)", "\n", res)
    res = re.sub(r"\s*(?:はてな|ぎもんふ|疑問符)", "？", res)
    res = re.sub(r"\s*(?:びっくりまーく|びっくりマーク|かんたんふ|感嘆符)", "！", res)
    res = re.sub(r"\s*(?:くてん|句点)", "。", res)
    res = re.sub(r"\s*(?:とうてん|読点)", "、", res)
    res = re.sub(r"(?<![\u4e00-\u9fff0-9０-９一二三四五六七八九〇零])\s*(?:てん|点)(?=$|[^\u3040-\u309F]|\s|[ぁ-ん])", "、", res)
    res = re.sub(r"(?<![\u4e00-\u9fff0-9０-９一二三四五六七八九〇零])\s*(?:まる|丸)(?=$|[^\u3040-\u309F]|\s|[あ-ん])", "。", res)
    for ph, w in masks:
        res = res.replace(ph, w)
    res = stage3_periods(res)
    res = re.sub(r"(^|[。！？\n\s])(しかし|そして|また|ただし|そのため|したがって|ですから|ですが|さらに|ちなみに|ところで|さて|まず|次に|最後に|実は|もちろん|幸い|あいにく|例えば|はい|いいえ|ええ)(?=[^、。！？\n])", r"\1\2、", res)
    out = []
    last_pos = 0
    last_c = -1
    for m in re.finditer(r"(?<=[\u3040-\u309F])(?<!で)(ので|から|けれど|けれども|けど|のに|たら|なら)(?=[^、。！？\n])", res):
        out.append(res[last_pos : m.start()])
        p = m.group(1)
        pos = m.start()
        if last_c >= 0 and (pos - last_c) < 5:
            out.append(p)
        else:
            out.append(p + "、")
            last_c = pos
        last_pos = m.end()
    out.append(res[last_pos:])
    res = "".join(out)
    for seg in re.split(r"[、。！？\n]", res):
        if len(seg) >= 18:
            for mk in ("については", "に関しては", "に対しては", "においては"):
                if mk in seg and (mk + "、") not in seg:
                    res = res.replace(mk, mk + "、")
                    break
    return stage5_cleanup(res)


def is_kanji_or_num(c):
    return is_kanji(c) or c in "0123456789０１２３４５６７８９一二三四五六七八九〇零十百千万億"


def should_replace_spoken_tok(toks, idx):
    surf = toks[idx][2]
    if surf not in ("てん", "点", "まる", "丸"):
        return False
    prev = toks[idx - 1] if idx > 0 else None
    nxt = toks[idx + 1] if idx + 1 < len(toks) else None
    if surf in ("点", "丸"):
        if prev is not None:
            if prev[2] and is_kanji_or_num(prev[2][-1]):
                return False
            if prev[6] in SPOKEN_KANJI_BLOCKED_LEFT:
                return False
        if nxt is not None:
            if nxt[2] and is_kanji_or_num(nxt[2][0]):
                return False
            if nxt[5] in SPOKEN_KANJI_BLOCKED_RIGHT:
                return False
        return True
    if prev is not None:
        if prev[6] in SPOKEN_HIRA_BLOCKED_LEFT:
            return False
        if prev[6] == "VERB_OTHER" and len(prev[2]) == 1 and prev[2] != "し":
            return False
    return True


def is_bound_right(toks, next_idx):
    if next_idx >= len(toks):
        return True
    nxt = toks[next_idx]
    fc = nxt[2][0]
    if fc in "、。！？\n」』）】)〜～…・,.":
        return True
    if nxt[5] in BOUND_RIGHT_ROLES:
        return True
    if nxt[5] == "FINAL_PARTICLE":
        if nxt[2] in ALWAYS_BOUND_FINAL_PARTICLES:
            return True
        if next_idx + 1 >= len(toks):
            return True
        aft = toks[next_idx + 1]
        if aft[2][0] in "、。！？\n」』）】)〜～…・,.":
            return True
        if aft[5] in ("FINAL_PARTICLE", "CASE_PARTICLE", "BOUND_PARTICLE", "SYMBOL"):
            return True
    return False


def format_morphological(text):
    if not text.strip():
        return text
    res = stage0_canonicalize(text.strip())
    masks = []
    for i, w in enumerate(PRESERVED_WORDS):
        if w in res:
            ph = f"\uE100_{i}_\uE101"
            masks.append((ph, w))
            res = res.replace(w, ph)
    res = re.sub(r"\s*(?:かいぎょう|改行)", "\n", res)
    res = re.sub(r"\s*(?:はてな|ぎもんふ|疑問符)", "？", res)
    res = re.sub(r"\s*(?:びっくりまーく|びっくりマーク|かんたんふ|感嘆符)", "！", res)
    res = re.sub(r"\s*(?:くてん|句点)", "。", res)
    res = re.sub(r"\s*(?:とうてん|読点)", "、", res)
    if any(k in res for k in ("てん", "点", "まる", "丸")):
        toks = viterbi_tokenize(res)
        buf = []
        for idx, tok in enumerate(toks):
            if should_replace_spoken_tok(toks, idx):
                while buf and buf[-1].isspace():
                    buf.pop()
                buf.append("、" if tok[2] in ("てん", "点") else "。")
            else:
                buf.append(tok[2])
        res = "".join(buf)
    for ph, w in masks:
        res = res.replace(ph, w)

    res = stage3_periods(res)

    toks = viterbi_tokenize(res)
    inserts = []
    last_boundary = 0
    last_comma = -1
    idx = 0
    while idx < len(toks):
        s, e, surf, lid, rid, lrole, rrole = toks[idx]
        if surf == "、":
            last_comma = s
            idx += 1
            continue
        if surf in ("。", "！", "？", "\n"):
            last_boundary = e
            last_comma = -1
            idx += 1
            continue
        at_start = idx == 0 or toks[idx - 1][2] in ("。", "！", "？", "\n")
        cat = "NON_BOUNDARY"
        b_end = e
        next_idx = idx + 1
        pred_ok = True
        tight_modal = False
        purpose_noni = False
        adv = 1
        if at_start:
            two = surf + toks[idx + 1][2] if idx + 1 < len(toks) else None
            if two in TWO_TOKEN_CONNECTIVES and idx + 2 < len(toks):
                cat = "SENTENCE_INITIAL_CONNECTIVE"
                b_end = toks[idx + 1][1]
                next_idx = idx + 2
                adv = 2
            elif surf in CLAUSE_START_CONNECTIVES and idx + 1 < len(toks):
                cat = "SENTENCE_INITIAL_CONNECTIVE"
                b_end = e
                next_idx = idx + 1
        if cat == "NON_BOUNDARY" and idx + 1 < len(toks) and rid in CONJ_TRIGGER_RIDS and surf.endswith(CONJ_TRIGGER_SURFACES):
            cat = "SUBORDINATE_CONJUNCTIVE"
            b_end = e
            next_idx = idx + 1
            if rid == 330 and surf == "から":
                pred_ok = idx > 0 and toks[idx - 1][6] in PREDICATE_OR_AUX_LEFT_ROLES
            if rid == 360 and idx > 0:
                pt = toks[idx - 1]
                purpose_noni = pt[6] == "VERB_BASE" and pt[2] not in PURPOSE_NONI_EXEMPT_VERBS
        if cat == "NON_BOUNDARY" and idx > 0 and idx + 2 < len(toks) and rid == 2080 and surf == "の" and toks[idx + 1][3] == 372 and toks[idx + 1][2] == "に":
            pt = toks[idx - 1]
            if pt[4] == 142 or pt[6] == "ADJ_BASE" or pt[2].endswith(("た", "だ")) or pt[2] == "な":
                cat = "SUBORDINATE_CONJUNCTIVE"
                b_end = toks[idx + 1][1]
                next_idx = idx + 2
                purpose_noni = pt[6] == "VERB_BASE" and pt[2] not in PURPOSE_NONI_EXEMPT_VERBS
                adv = 2
        if cat == "NON_BOUNDARY" and idx + 1 < len(toks) and rid in COND_TRIGGER_RIDS and surf.endswith(("たら", "だら", "なら")):
            cat = "CONDITIONAL_AUXILIARY"
            b_end = e
            next_idx = idx + 1
            nt = toks[next_idx][2]
            tight_modal = nt in TIGHT_MODAL_COMPLEMENTS or (rid in (140, 141) and nt == "かし")
        if cat != "NON_BOUNDARY":
            sarani_idiom = cat == "SENTENCE_INITIAL_CONNECTIVE" and surf == "さらに" and next_idx < len(toks) and toks[next_idx][2] in SARANI_IDIOMS
            nb = sarani_idiom or is_bound_right(toks, next_idx)
            lbc = max(last_boundary, last_comma)
            left_len = b_end - lbc
            dist = (b_end - last_comma) if last_comma >= 0 else 10**9
            suppress = (
                nb
                or (cat == "SUBORDINATE_CONJUNCTIVE" and not pred_ok)
                or (cat == "CONDITIONAL_AUXILIARY" and tight_modal)
                or (cat == "SUBORDINATE_CONJUNCTIVE" and purpose_noni)
            )
            if not suppress:
                if cat == "SENTENCE_INITIAL_CONNECTIVE" or (left_len >= 4 and dist >= 5):
                    inserts.append(b_end)
                    last_comma = b_end
        idx += adv

    if inserts:
        parts = []
        prev_off = 0
        for pos in inserts:
            parts.append(res[prev_off:pos])
            parts.append("、")
            prev_off = pos
        parts.append(res[prev_off:])
        res = "".join(parts)

    # Long-span topic comma (per-segment exact offset)
    seg_out = []
    s_start = 0
    while s_start <= len(res):
        s_end = s_start
        while s_end < len(res) and res[s_end] not in "、。！？\n":
            s_end += 1
        seg = res[s_start:s_end]
        did = False
        if len(seg) >= 18:
            for mk in ("については", "に関しては", "に対しては", "においては"):
                li = seg.find(mk)
                ao = li + len(mk)
                if li >= 0 and ao < len(seg):
                    rr = seg[ao:]
                    if not rr.startswith(("ない", "なく", "ず")):
                        seg_out.append(seg[:ao] + "、" + seg[ao:])
                        did = True
                        break
        if not did:
            seg_out.append(seg)
        if s_end < len(res):
            seg_out.append(res[s_end])
            s_start = s_end + 1
        else:
            break
    res = "".join(seg_out)
    return stage5_cleanup(res)


def eval_diagnostic_suite():
    with open(DIAG_DATASET_PATH, "r", encoding="utf-8") as f:
        cases = json.load(f)
    base_ok = 0
    new_ok = 0
    by_cat = {}
    new_misses = []
    for c in cases:
        cat = c["category"]
        by_cat.setdefault(cat, {"total": 0, "baseline_ok": 0, "new_ok": 0})
        by_cat[cat]["total"] += 1
        b_out = format_baseline(c["input"])
        n_out = format_morphological(c["input"])
        if b_out == c["expected"]:
            base_ok += 1
            by_cat[cat]["baseline_ok"] += 1
        if n_out == c["expected"]:
            new_ok += 1
            by_cat[cat]["new_ok"] += 1
        else:
            new_misses.append((c["id"], c["input"], n_out, c["expected"]))
    return len(cases), base_ok, new_ok, by_cat, new_misses


def eval_corpus_1000():
    with open(EVAL_1000_PATH, "r", encoding="utf-8") as f:
        ds = json.load(f)
    base_unnatural = 0
    new_unnatural = 0
    for item in ds:
        raw = item["sentence"].replace("、", "").replace("。", "")
        b = format_baseline(raw)
        n = format_morphological(raw)
        b_cnt = b.count("、")
        n_cnt = n.count("、")
        gt_cnt = item["sentence"].count("、")
        # Check whether comma count matches or unnatural splits occurred
        if b_cnt > gt_cnt:
            base_unnatural += b_cnt - gt_cnt
        if n_cnt > gt_cnt:
            new_unnatural += n_cnt - gt_cnt
    return len(ds), base_unnatural, new_unnatural


def count_tp_fp_on_7501():
    with open(EVAL_10000_PATH, "r", encoding="utf-8") as f:
        rows = [json.loads(line) for line in f]
    texts = sorted({(r.get("context_prev", "") + r.get("ground_truth", "")).replace("，", "、").replace("．", "。") for r in rows if len(r.get("context_prev", "") + r.get("ground_truth", "")) >= 10})

    def comma_offsets(s):
        offs = set()
        ri = 0
        for ch in s:
            if ch == "、":
                offs.add(ri)
            else:
                ri += 1
        return offs

    b_tp, b_fp = 0, 0
    n_tp, n_fp = 0, 0
    t0 = time.time()
    for gt in texts:
        raw = gt.replace("、", "")
        gt_offs = comma_offsets(gt)
        b_out = format_baseline(raw)
        n_out = format_morphological(raw)
        if len(b_out.replace("、", "")) == len(raw):
            for o in comma_offsets(b_out):
                if o in gt_offs:
                    b_tp += 1
                else:
                    b_fp += 1
        if len(n_out.replace("、", "")) == len(raw):
            for o in comma_offsets(n_out):
                if o in gt_offs:
                    n_tp += 1
                else:
                    n_fp += 1
    dt = time.time() - t0
    return len(texts), dt, b_tp, b_fp, n_tp, n_fp


def main():
    total_diag, base_diag_ok, new_diag_ok, by_cat, new_misses = eval_diagnostic_suite()
    n1000, b_extra_1000, n_extra_1000 = eval_corpus_1000()
    n7501, dt7501, b_tp, b_fp, n_tp, n_fp = count_tp_fp_on_7501()

    b_prec = b_tp / (b_tp + b_fp) * 100 if (b_tp + b_fp) else 0.0
    n_prec = n_tp / (n_tp + n_fp) * 100 if (n_tp + n_fp) else 0.0

    results = {
        "diagnostic_166": {
            "total": total_diag,
            "baseline_passed": base_diag_ok,
            "baseline_accuracy_pct": round(base_diag_ok / total_diag * 100, 2),
            "morphological_passed": new_diag_ok,
            "morphological_accuracy_pct": round(new_diag_ok / total_diag * 100, 2),
            "by_category": by_cat,
            "remaining_misses": new_misses,
        },
        "eval_dataset_1000": {
            "total_sentences": n1000,
            "baseline_extra_commas": b_extra_1000,
            "morphological_extra_commas": n_extra_1000,
            "extra_comma_reduction_pct": round((b_extra_1000 - n_extra_1000) / max(1, b_extra_1000) * 100, 2),
        },
        "eval_corpus_7501": {
            "total_texts": n7501,
            "elapsed_sec": round(dt7501, 2),
            "baseline_tp": b_tp,
            "baseline_fp": b_fp,
            "baseline_precision_pct": round(b_prec, 2),
            "morphological_tp": n_tp,
            "morphological_fp": n_fp,
            "morphological_precision_pct": round(n_prec, 2),
            "fp_reduction_pct": round((b_fp - n_fp) / max(1, b_fp) * 100, 2),
        },
    }

    with open(RESULTS_OUT_PATH, "w", encoding="utf-8") as f:
        json.dump(results, f, ensure_ascii=False, indent=2)

    print(json.dumps(results, ensure_ascii=False, indent=2))


if __name__ == "__main__":
    main()
