#!/usr/bin/env python3
"""
evaluate_jp_asr_decoding.py: Reproducible CUJ-1 ReazonSpeech decoding comparison.

Compares `modified_beam_search` (max_active_paths=8, previous no-hotwords prod)
vs `greedy_search` (new no-hotwords prod via AsrDecodingPolicy) on all 400
CUJ-1 items (`homophones` 250 + `negative_control` 150) using the local
ReazonSpeech Zipformer ONNX model in `tools/models/reazonspeech/`.

Exports `eval/eis/live_jp_asr_decoding_results.json` (raw hypotheses + timings).
"""

import argparse
import json
import os
import sys
import time

import sherpa_onnx
import soundfile as sf

REPO_ROOT = os.path.abspath(os.path.join(os.path.dirname(__file__), ".."))
MODEL_DIR = os.path.join(REPO_ROOT, "tools", "models", "reazonspeech")
AUDIO_DIR = os.path.join(REPO_ROOT, "eval", "audio")
DATASET_FILE = os.path.join(REPO_ROOT, "eval", "dataset.json")
OUT_FILE = os.path.join(REPO_ROOT, "eval", "eis", "live_jp_asr_decoding_results.json")

sys.path.insert(0, os.path.join(REPO_ROOT, "eval", "eis"))
import klm  # noqa: E402
from adapters import split_of  # noqa: E402


def sanitize_jp_brackets(text: str) -> str:
    """Mirror of JapaneseAsrArtifactSanitizer.sanitize for offline reporting."""
    s = text.strip()
    pairs = [("〈", "〉"), ("《", "》"), ("［", "］")]
    for op, cl in pairs:
        if len(s) >= 2 and s.startswith(op) and s.endswith(cl) and s.count(op) == 1 and s.count(cl) == 1:
            s = s[1:-1].strip()
    while s:
        if any(s.startswith(op) and s.count(cl) < s.count(op) for op, cl in pairs):
            s = s[1:].strip()
        elif any(s.endswith(cl) and s.count(op) < s.count(cl) for op, cl in pairs):
            s = s[:-1].strip()
        else:
            break
    return s


def build_recognizer(model_dir: str, method: str, max_active_paths: int, num_threads: int) -> sherpa_onnx.OfflineRecognizer:
    return sherpa_onnx.OfflineRecognizer.from_transducer(
        encoder=os.path.join(model_dir, "encoder-epoch-99-avg-1.int8.onnx"),
        decoder=os.path.join(model_dir, "decoder-epoch-99-avg-1.onnx"),
        joiner=os.path.join(model_dir, "joiner-epoch-99-avg-1.onnx"),
        tokens=os.path.join(model_dir, "tokens.txt"),
        num_threads=num_threads,
        sample_rate=16000,
        feature_dim=80,
        decoding_method=method,
        max_active_paths=max_active_paths,
        modeling_unit="cjkchar",
    )


def summarize(label: str, rows: list[dict], key: str, apply_sanitize: bool = True) -> dict:
    tot_ch = tot_t = 0.0
    exact = tot_err = tot_ref = 0
    tot_lat = 0.0
    for r in rows:
        hyp = sanitize_jp_brackets(r[key]) if apply_sanitize else r[key]
        ng = klm.normalize_for_asr(r["sentence"])
        nh = klm.normalize_for_asr(hyp)
        if ng == nh:
            exact += 1
        for ref_s, hyp_s in klm.error_spans(ng, nh):
            tot_err += max(len(ref_s), len(hyp_s))
        tot_ref += len(ng)
        lat_s = r[f"{key}_lat_s"]
        tot_lat += lat_s
        ch, t = klm.voice_item_time(r["sentence"], hyp, lat_s)
        tot_ch += ch
        tot_t += t
    eis = (tot_ch / tot_t * 60.0) if tot_t > 0 else 0.0
    cer = (tot_err / tot_ref * 100.0) if tot_ref > 0 else 0.0
    print(
        f"{label:32s} | n={len(rows):3d} | EIS={eis:6.2f} cpm | CER={cer:5.2f}% "
        f"| EM={exact:3d}/{len(rows)} ({exact/len(rows)*100:4.1f}%) | lat={tot_lat:.1f}s",
        flush=True,
    )
    return {"n": len(rows), "eis_cpm": round(eis, 2), "cer_pct": round(cer, 2), "exact": exact, "latency_s": round(tot_lat, 2)}


def main() -> None:
    parser = argparse.ArgumentParser()
    parser.add_argument("--model-dir", default=MODEL_DIR)
    parser.add_argument("--num-threads", type=int, default=4)
    parser.add_argument("--out", default=OUT_FILE)
    args = parser.parse_args()

    with open(DATASET_FILE, encoding="utf-8") as f:
        dataset = [x for x in json.load(f) if x["category"] in ("homophones", "negative_control")]
    print(f"Loaded CUJ-1 items: {len(dataset)}", flush=True)

    audios = {}
    total_audio_s = 0.0
    for it in dataset:
        data, sr = sf.read(os.path.join(AUDIO_DIR, f"{it['id']}.wav"), dtype="float32")
        audios[it["id"]] = (data, sr)
        total_audio_s += len(data) / float(sr)
    print(f"Total audio duration: {total_audio_s:.1f}s", flush=True)

    rec_mbs8 = build_recognizer(args.model_dir, "modified_beam_search", 8, args.num_threads)
    rec_greedy = build_recognizer(args.model_dir, "greedy_search", 1, args.num_threads)

    items_out = {}
    rows = []
    for idx, it in enumerate(dataset, 1):
        iid = it["id"]
        data, sr = audios[iid]

        t0 = time.perf_counter()
        s_m = rec_mbs8.create_stream()
        s_m.accept_waveform(sr, data)
        rec_mbs8.decode_stream(s_m)
        mbs_lat = time.perf_counter() - t0
        mbs_text = s_m.result.text.strip()

        t0 = time.perf_counter()
        s_g = rec_greedy.create_stream()
        s_g.accept_waveform(sr, data)
        rec_greedy.decode_stream(s_g)
        grd_lat = time.perf_counter() - t0
        grd_text = s_g.result.text.strip()

        sp = split_of(iid)
        items_out[iid] = {
            "split": sp,
            "category": it["category"],
            "mbs8_raw": mbs_text,
            "mbs8_lat_s": round(mbs_lat, 4),
            "greedy_raw": grd_text,
            "greedy_lat_s": round(grd_lat, 4),
        }
        rows.append({
            "id": iid,
            "split": sp,
            "sentence": it["sentence"],
            "mbs8": mbs_text,
            "mbs8_lat_s": mbs_lat,
            "greedy": grd_text,
            "greedy_lat_s": grd_lat,
        })
        if idx % 100 == 0 or idx == len(dataset):
            print(f"  progress: {idx}/{len(dataset)}", flush=True)

    payload = {
        "model": "sherpa-onnx-zipformer-ja-reazonspeech-2024-08-01 (int8)",
        "num_threads": args.num_threads,
        "total_items": len(rows),
        "total_audio_s": round(total_audio_s, 2),
        "summary": {},
        "items": items_out,
    }
    for sp in ("dev", "test", "all"):
        sub = rows if sp == "all" else [r for r in rows if r["split"] == sp]
        print(f"\n=== CUJ-1 [{sp}] (sanitized) ===", flush=True)
        m_s = summarize("mbs8 (paths=8, old prod)", sub, "mbs8", apply_sanitize=True)
        g_s = summarize("greedy (no hotwords, new prod)", sub, "greedy", apply_sanitize=True)
        win_g = win_m = tie = 0
        for r in sub:
            ms, gs = sanitize_jp_brackets(r["mbs8"]), sanitize_jp_brackets(r["greedy"])
            if ms == gs:
                continue
            ng = klm.normalize_for_asr(r["sentence"])
            em = sum(max(len(a), len(b)) for a, b in klm.error_spans(ng, klm.normalize_for_asr(ms)))
            eg = sum(max(len(a), len(b)) for a, b in klm.error_spans(ng, klm.normalize_for_asr(gs)))
            if eg < em:
                win_g += 1
            elif em < eg:
                win_m += 1
            else:
                tie += 1
        print(f"  paired W/L: greedy_win={win_g}, mbs8_win={win_m}, tie={tie}", flush=True)
        payload["summary"][sp] = {
            "mbs8_sanitized": m_s,
            "greedy_sanitized": g_s,
            "paired_greedy_win": win_g,
            "paired_mbs8_win": win_m,
            "paired_tie": tie,
        }

    os.makedirs(os.path.dirname(args.out), exist_ok=True)
    with open(args.out, "w", encoding="utf-8") as f:
        json.dump(payload, f, ensure_ascii=False, indent=2)
    print(f"\nWrote {args.out}", flush=True)


if __name__ == "__main__":
    main()
