#!/usr/bin/env python3
"""P0-1: Pure-stdlib acoustic robustness & VAD stress-test harness for JotInput.

Reads 16kHz mono PCM16 WAV files from eval/audio/ (and optional real-speech recordings
listed in eval/real_speech/manifest.json), applies deterministic noise / volume / tempo
stress conditions, runs a faithful mirror of StreamingVadProcessor's adaptive noise-floor
VAD state machine, and writes eval/acoustic_robustness_results.json.

No numpy/scipy/onnxruntime required (runs cleanly in minimal CI/devbox environments).
"""
from __future__ import annotations

import argparse
import json
import math
import pathlib
import random
import struct
import wave
from typing import Any

REPO_ROOT = pathlib.Path(__file__).resolve().parent.parent
DEFAULT_AUDIO_DIR = REPO_ROOT / "eval" / "audio"
REAL_MANIFEST = REPO_ROOT / "eval" / "real_speech" / "manifest.json"
DEFAULT_OUT = REPO_ROOT / "eval" / "acoustic_robustness_results.json"

SAMPLE_RATE = 16000
CHUNK_SIZE = 1024  # 64 ms at 16kHz


class AdaptiveVadMirror:
    """Faithful stdlib mirror of StreamingVadProcessor.kt energy/noise-floor VAD."""

    def __init__(
        self,
        sample_rate: int = SAMPLE_RATE,
        speech_threshold: float = 0.024,
        silence_threshold: float = 0.018,
        silence_duration_ms: int = 450,
        micro_pause_duration_ms: int = 200,
        min_sentence_duration_ms: int = 800,
        min_speech_duration_ms: int = 180,
    ) -> None:
        self.sample_rate = sample_rate
        self.speech_threshold = speech_threshold
        self.silence_threshold = silence_threshold
        self.silence_duration_ms = silence_duration_ms
        self.micro_pause_duration_ms = micro_pause_duration_ms
        self.min_sentence_duration_ms = min_sentence_duration_ms
        self.min_speech_duration_ms = min_speech_duration_ms
        self.reset()

    def reset(self) -> None:
        self.state = "SILENCE"
        self.noise_floor = 0.015
        self.total_chunks = 0
        self.recent_amps: list[float] = []
        self.speech_samples = 0
        self.silence_samples = 0
        self.consecutive_speech = 0
        self.captured_chunks: list[int] = []  # sample lengths of flushed chunks

    def process_chunk(self, samples: list[int]) -> None:
        count = len(samples)
        if count <= 0:
            return
        avg_amp = min(1.0, max(0.0, (sum(abs(x) for x in samples) / count) / 32768.0))
        if self.total_chunks == 0:
            self.noise_floor = max(0.005, min(avg_amp, 0.030))
        self.total_chunks += 1
        self.recent_amps.append(avg_amp)
        if len(self.recent_amps) > 24:
            self.recent_amps.pop(0)
        if len(self.recent_amps) >= 4:
            target_floor = max(0.004, min(min(self.recent_amps), 0.035))
            if target_floor < self.noise_floor:
                self.noise_floor = max(0.003, self.noise_floor * 0.70 + target_floor * 0.30)
            else:
                self.noise_floor = min(0.035, self.noise_floor * 0.94 + target_floor * 0.06)

        eff_silence = max(self.silence_threshold, self.noise_floor + 0.005)
        eff_speech = max(self.speech_threshold, eff_silence + 0.005)

        if self.state == "SILENCE":
            if avg_amp >= eff_speech:
                self.consecutive_speech += 1
                if self.consecutive_speech >= 2:
                    self.state = "SPEECH"
                    self.speech_samples = count
                    self.silence_samples = 0
                    self.consecutive_speech = 0
            else:
                self.consecutive_speech = 0
        else:
            self.speech_samples += count
            speech_ms = (self.speech_samples * 1000) // self.sample_rate
            if avg_amp < eff_silence:
                self.silence_samples += count
                silence_ms = (self.silence_samples * 1000) // self.sample_rate
                if (speech_ms >= self.min_sentence_duration_ms and silence_ms >= self.micro_pause_duration_ms) or (
                    silence_ms >= self.silence_duration_ms
                ):
                    if speech_ms >= self.min_speech_duration_ms:
                        self.captured_chunks.append(self.speech_samples)
                    self.state = "SILENCE"
                    self.speech_samples = 0
                    self.silence_samples = 0
            else:
                self.silence_samples = 0

    def feed_signal(self, samples: list[int], append_silence_ms: int = 700) -> list[int]:
        self.reset()
        padded = list(samples) + [0] * int(self.sample_rate * append_silence_ms / 1000)
        for i in range(0, len(padded), CHUNK_SIZE):
            self.process_chunk(padded[i : i + CHUNK_SIZE])
        return list(self.captured_chunks)


def read_wav_pcm16(path: pathlib.Path) -> list[int]:
    with wave.open(str(path), "rb") as w:
        assert w.getnchannels() == 1 and w.getsampwidth() == 2 and w.getframerate() == SAMPLE_RATE, (
            f"Unsupported WAV format in {path}: ch={w.getnchannels()} width={w.getsampwidth()} sr={w.getframerate()}"
        )
        raw = w.readframes(w.getnframes())
    return list(struct.unpack(f"<{len(raw) // 2}h", raw))


def rms(samples: list[int]) -> float:
    if not samples:
        return 0.0
    return math.sqrt(sum(s * s for s in samples) / len(samples))


def clamp16(val: float) -> int:
    if val > 32767.0:
        return 32767
    if val < -32768.0:
        return -32768
    return int(val)


def mix_noise_snr(samples: list[int], snr_db: float, seed: int) -> list[int]:
    rng = random.Random(seed)
    sig_rms = rms(samples)
    if sig_rms <= 1e-6:
        return list(samples)
    # Pink-ish low-pass noise by simple AR(1) filter over white noise
    raw_noise: list[float] = []
    prev = 0.0
    for _ in range(len(samples)):
        w = rng.gauss(0.0, 1.0)
        prev = 0.65 * prev + 0.35 * w
        raw_noise.append(prev)
    n_rms = math.sqrt(sum(x * x for x in raw_noise) / len(raw_noise))
    target_noise_rms = sig_rms / (10.0 ** (snr_db / 20.0))
    scale = target_noise_rms / max(1e-9, n_rms)
    return [clamp16(s + n * scale) for s, n in zip(samples, raw_noise)]


def scale_gain_db(samples: list[int], gain_db: float) -> list[int]:
    factor = 10.0 ** (gain_db / 20.0)
    return [clamp16(s * factor) for s in samples]


def resample_linear(samples: list[int], speed: float) -> list[int]:
    out_len = max(1, int(len(samples) / speed))
    out: list[int] = []
    for i in range(out_len):
        pos = i * speed
        lo = int(pos)
        hi = min(len(samples) - 1, lo + 1)
        frac = pos - lo
        out.append(clamp16(samples[lo] * (1.0 - frac) + samples[hi] * frac))
    return out


def make_ambient_noise(duration_s: float, amp_rms: float, seed: int) -> list[int]:
    rng = random.Random(seed)
    n = int(SAMPLE_RATE * duration_s)
    prev = 0.0
    out: list[int] = []
    for _ in range(n):
        prev = 0.70 * prev + 0.30 * rng.gauss(0.0, amp_rms)
        out.append(clamp16(prev))
    return out


def evaluate_real_manifest(manifest_path: pathlib.Path) -> dict[str, Any]:
    if not manifest_path.is_file():
        return {"present": False, "valid": False, "count": 0, "errors": ["Missing manifest"]}
    manifest = json.loads(manifest_path.read_text(encoding="utf-8"))
    items = manifest.get("items", [])
    errors: list[str] = []
    required_keys = {"id", "speaker", "device", "environment", "snr_label", "audio_path", "transcript", "language"}
    for idx, it in enumerate(items):
        missing = required_keys - set(it.keys())
        if missing:
            errors.append(f"Item {idx} missing keys: {sorted(missing)}")
        elif not (REPO_ROOT / it["audio_path"]).is_file():
            errors.append(f"Item {it['id']} audio missing: {it['audio_path']}")
    return {
        "present": True,
        "valid": len(errors) == 0,
        "count": len(items),
        "target_sample_count": manifest.get("recording_protocol", {}).get("target_sample_count", 60),
        "status": "READY_FOR_COLLECTION" if not items else ("VALID" if not errors else "INVALID"),
        "errors": errors,
    }


def run_eval(limit: int = 30) -> dict[str, Any]:
    wavs = sorted(DEFAULT_AUDIO_DIR.glob("item_*.wav"))[:limit]
    if not wavs:
        raise FileNotFoundError(f"No WAV files found under {DEFAULT_AUDIO_DIR}")

    vad = AdaptiveVadMirror()
    conditions = [
        ("clean", lambda s, i: s),
        ("snr_15db", lambda s, i: mix_noise_snr(s, 15.0, 1000 + i)),
        ("snr_10db", lambda s, i: mix_noise_snr(s, 10.0, 2000 + i)),
        ("snr_5db", lambda s, i: mix_noise_snr(s, 5.0, 3000 + i)),
        ("snr_0db", lambda s, i: mix_noise_snr(s, 0.0, 4000 + i)),
        ("quiet_minus12db", lambda s, i: scale_gain_db(s, -12.0)),
        ("slow_085x", lambda s, i: resample_linear(s, 0.85)),
        ("fast_120x", lambda s, i: resample_linear(s, 1.20)),
    ]

    raw_signals = [read_wav_pcm16(w) for w in wavs]
    condition_results: dict[str, Any] = {}
    for name, fn in conditions:
        detected = 0
        chunk_counts: list[int] = []
        floor_end: list[float] = []
        for idx, sig in enumerate(raw_signals):
            stressed = fn(sig, idx)
            chunks = vad.feed_signal(stressed)
            if chunks:
                detected += 1
            chunk_counts.append(len(chunks))
            floor_end.append(vad.noise_floor)
        condition_results[name] = {
            "samples": len(raw_signals),
            "speech_capture_recall_pct": round(100.0 * detected / len(raw_signals), 2),
            "avg_chunks_per_utterance": round(sum(chunk_counts) / len(chunk_counts), 2),
            "avg_final_noise_floor": round(sum(floor_end) / len(floor_end), 5),
        }

    # Negative control: pure ambient noise (low/moderate/cafe-like RMS)
    neg_triggers = 0
    neg_trials = 10
    for idx in range(neg_trials):
        amb = make_ambient_noise(duration_s=5.0, amp_rms=260.0 + idx * 25.0, seed=9000 + idx)
        if vad.feed_signal(amb, append_silence_ms=500):
            neg_triggers += 1

    return {
        "schema_version": 1,
        "source_audio": "eval/audio/ (synthetic TTS baseline + deterministic acoustic stress)",
        "samples_per_condition": len(raw_signals),
        "conditions": condition_results,
        "ambient_noise_negative_control": {
            "trials": neg_trials,
            "false_triggers": neg_triggers,
            "false_trigger_rate_pct": round(100.0 * neg_triggers / neg_trials, 2),
        },
        "real_speech_manifest": evaluate_real_manifest(REAL_MANIFEST),
    }


def main() -> int:
    ap = argparse.ArgumentParser()
    ap.add_argument("--limit", type=int, default=30)
    ap.add_argument("--output", type=pathlib.Path, default=DEFAULT_OUT)
    args = ap.parse_args()

    res = run_eval(limit=args.limit)
    args.output.write_text(json.dumps(res, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
    print(f"Acoustic robustness eval complete ({res['samples_per_condition']} samples/cond) -> {args.output}")
    for name, m in res["conditions"].items():
        print(
            f"  {name:<16} recall={m['speech_capture_recall_pct']:6.2f}% "
            f"chunks={m['avg_chunks_per_utterance']:.2f} floor={m['avg_final_noise_floor']:.4f}"
        )
    neg = res["ambient_noise_negative_control"]
    print(f"  ambient_neg      false_triggers={neg['false_triggers']}/{neg['trials']} ({neg['false_trigger_rate_pct']:.2f}%)")
    rs = res["real_speech_manifest"]
    print(f"  real_speech      status={rs['status']} count={rs['count']}/{rs['target_sample_count']}")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
