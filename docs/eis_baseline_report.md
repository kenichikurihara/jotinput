# EIS-v2 ベースラインレポート

> 自動生成: `python3 eval/eis/run_eis.py --report`。定義は [`prd_top_level.md`](prd_top_level.md)。
> **EIS-v1 からの主要改善**: CUJ-2 ハードコード予測水増しの撤廃・実エンジン 400 件ゼロリーク統合・
> 本番固定パラメータ (`alpha=0.00`) への一致・実 JVM ペアード SLM OFF アブレーション（`LiveSlmPairedEvaluationTest`）・
> CUJ-3 4バケット均衡化・Swipe 改善/劣化ペア保持・分割内スケーリング（dev→test リーク排除）。**EIS-v1 の数値とは直接比較不可。**

## 1. ヘッドライン（凍結 test 分割, bootstrap B=1000）

**EIS = 129.9 文字/分**（95% CI 122.8 – 137.5）

| CUJ | 重み | EIS_c (文字/分) | 95% CI | dev EIS_c | n (test) | 状態 |
| :--- | :---: | :---: | :---: | :---: | :---: | :--- |
| CUJ-1 | 0.40 | 210.3 | 198.8 – 222.2 | 216.8 | 123 | OK |
| CUJ-2 | 0.35 | 81.5 | 76.4 – 86.8 | 78.4 | 263 | OK |
| CUJ-3 | 0.15 | 119.8 | 94.9 – 162.7 | 126.9 | 235 | OK |
| CUJ-4 | 0.10 | 399.5 | 368.7 – 434.6 | 390.0 | 399 | OK |

dev 分割の全体 EIS = 129.0（参考。チューニングは dev のみで行う）。

## 2. アブレーション（EIS の感度確認）

| 変更 | 全体 EIS | Δ | Δ 95% CI |
| :--- | :---: | :---: | :---: |
| 予測候補なし (CUJ-2: 変換のみ) | 125.8 | -4.11 | -5.62 … -2.92 |
| 予測/変換 SLM OFF (CUJ-2: Mozc 単体) | 128.9 | -0.95 | -1.69 … -0.33 |
| ユーザー辞書・修正学習なし (CUJ-3) | 125.8 | -4.05 | -6.27 … -1.34 |
| 英語音声 ITN/PnC OFF (CUJ-4: Parakeet 生出力) | 129.0 | -0.88 | -1.17 … -0.64 |
| Swipe ContextLM OFF (CUJ-4: 空間モデルのみ) | 129.9 | -0.02 | -0.04 … +0.01 |
| 音声に辞書バイアス適用 (CUJ-1: hybrid) | 129.8 | -0.09 | -0.70 … +0.55 |

### 2.1 辞書登録の効果は「登録語の再利用回数」の仮定に依存する

| 再利用回数 n | EIS_3 辞書あり | EIS_3 辞書なし | 全体 EIS 辞書あり | 全体 EIS 辞書なし | delta |
| :---: | :---: | :---: | :---: | :---: | :---: |
| 1 | 72.8 | 100.0 | 117.5 | 125.8 | +8.30 |
| 3 | 119.8 | 100.0 | 129.9 | 125.8 | -4.05 |
| 5 | 137.6 | 100.0 | 132.7 | 125.8 | -6.84 |
| 7 | 146.9 | 100.0 | 133.9 | 125.8 | -8.07 |
| 10 | 154.8 | 100.0 | 134.8 | 125.8 | -9.01 |
| 20 | 165.2 | 100.0 | 136.0 | 125.8 | -10.12 |

## 3. 診断内訳（ITN / 句読点 / レガシー SLM キャッシュ）

### 3.1 英語音声 ITN 分離診断（test 分割）

| サブセット | n | EIS (文字/分) |
| :--- | :---: | :---: |
| 全体（PnC+ITN 込み） | 89 | 554.0 |
| numbers_dates 除外 | 74 | 555.1 |
| numbers_dates のみ（ITN 後） | 15 | 549.1 |
| 全体（Parakeet 生出力） | 89 | 350.7 |
| numbers_dates のみ（Parakeet 生出力） | 15 | 184.7 |
| 全体（小文字・記号除去・対称比較） | 89 | 597.8 |

### 3.2 日本語音声句読点 自然コーパス診断

- 診断 166 件: **100.0%**
- 自然コーパス 7,501 文 読点 Precision: **63.41%**（FP 176 件）
- `eval/dataset.json` 1,000 文 過剰読点: **24 件**

### 3.3 レガシー SLM キャッシュ診断（2026-10-27 pre-Finding-37, 全8候補復元済み, test 分割）

> `eval/slm_mandatory_rerank_eval_results.json` は Finding 37 以前（長さ正規化 `NLL/L`, `alpha=0.05`, `dictCostPenalty` 未適用）の
> 古いキャッシュであり、Top-3 切り詰めバグ修正（`logprobs` から全8候補復元）後も `suite_2_collocations` の品質が現行本番と乖離するため、
> CUJ-2 ヘッドラインから退役させ実 JVM ペアード評価（`LiveSlmPairedEvaluationTest` / `eval/eis/live_slm_paired_results.json`）へ置換済み。

| スイート | n | Mozc Top-1 | Legacy SLM Top-1 | Mozc EIS | Legacy SLM EIS | miss (base/slm) |
| :--- | :---: | :---: | :---: | :---: | :---: | :---: |
| `suite_1_homophones` | 13 | 53.9% | 76.9% | 51.3 | 51.7 | 0/0 |
| `suite_2_collocations` | 13 | 92.3% | 46.1% | 83.0 | 77.0 | 1/1 |

## 4. ガードレール（本実行では未検証）

| ガードレール | 検証手段 | 本実行 |
| :--- | :--- | :---: |
| G1 完全オフライン & ログ非露出 | ImePrivacyDecisionModelTest + log_output_privacy.als + コードレビュー | UNVERIFIED |
| G2 音声句読点の非回帰 & 自然文 Precision | JapanesePunctuationEvaluationTest + eval_corpus_7501 | UNVERIFIED |
| G3 テキストを壊さない & 遅着スワップ 0% | VoiceInputArbitratorTest + AntiJitterMistapEvaluationTest + Alloy | UNVERIFIED |
| G4 ユーザーデータ永続性 | 辞書永続性テスト | UNVERIFIED |
| G5 クラッシュ/ANR 0 | deploy.sh + logcat (両ターゲット) | UNVERIFIED |
| G6 CUJ-0 完走 | オンボーディング DMN/Alloy + 実機 | UNVERIFIED |
| G7 応答性上限 | just bench-strict (ImeLatencyAndAsyncTest ほか) | UNVERIFIED |
| G8 APK ≤ 110MB / 電力 | CI / ODPM | UNVERIFIED |
| G9 DDD 境界 | DddArchitectureKonsistTest | UNVERIFIED |

## 5. 既知の限界（解釈時に必ず読むこと）

- **CUJ-1**: Source: eval/dataset.json (homophones 250 + negative_control 150) x eval_checkpoint.json predictions.
- **CUJ-1**: Audio is synthetic TTS (eval/audio); real-speech gap is unmeasured (manifest ready in eval/real_speech/manifest.json).
- **CUJ-1**: Punctuation stripped before alignment; punctuation precision on 7,501 natural sentences is tracked in diagnostics and guardrail G2.
- **CUJ-1**: VAD stress robustness across SNR 0-15dB and ambient controls is tracked in eval/acoustic_robustness_results.json.
- **CUJ-1**: Live JVM post-processing: JapaneseAsrArtifactSanitizer.sanitize (TV-caption bracket removal; isolates bracket cleanup from Arabic numeral normalization).
- **CUJ-1**: No-hotwords shipped decoding: ReazonSpeech greedy_search via AsrDecodingPolicy (eval/eis/live_jp_asr_decoding_results.json; -33% latency, +5.71 cpm on frozen test vs modified_beam_search=8).
- **CUJ-2**: live_corpus: 400 zero-leakage stratified items (200 dev / 200 test) from tools/eval_dataset_10000.jsonl x tools/mozc_eval/splits.json via live JVM KanaKanjiEngine + NextPhrasePredictor (50% char share per split; powers no_prediction ablation).
- **CUJ-2**: live_slm_paired: 227 zero-leakage paired items (non-user_dict) from eval/lm_first_nll_cache.json scored via live JVM KanaKanjiEngine + ConnectionMatrix + DMN SlmInvocationGate + LlmReranker.scoreAndRankPool (alpha=0.00, lambda_obs=0.50, gamma_user=3.00; 50% char share per split; powers no_slm ablation).
- **CUJ-2**: Legacy 2026-10-27 pre-Finding-37 slm_mandatory_rerank_eval_results.json (length-normalized NLL/L, alpha=0.05) retired from headline CUJ-2 and retained under diagnostics with full-8 reconstruction.
- **CUJ-2**: All sub-bucket character shares are balanced independently within each split (zero dev->test leakage).
- **CUJ-3**: Balanced per-split character shares: jp_voice_dict=40%, en_voice_dict=20%, voice_correction=20%, jp_flick_dict=20% (replaces EIS-v1 99.3% voice / 0.7% flick skew).
- **CUJ-3**: Explicit dictionary registration cost 12s amortised over 3 uses (jp_voice_dict, en_voice_dict positives, jp_flick_dict).
- **CUJ-3**: voice_correction (0s registration cost; passive learning from user edits) is rate-reconstructed from eval/voice_correction_eval_results.json Method_D_FullHybrid vs Baseline.
- **CUJ-3**: jp_flick_dict scored with production constants (alpha=0.00, lambda_obs=0.50, gamma_user=3.00, eps=0.05).
- **CUJ-3**: jp_voice_dict includes live JVM JapaneseAsrArtifactSanitizer.sanitize TV-caption bracket removal.
- **CUJ-4**: English VOICE: 300 benchmark samples evaluated on NVIDIA Parakeet TDT-CTC 110M + live JVM EnglishVoicePostProcessor ITN/PnC (test WER 23.4% -> 6.41%, numbers_dates WER 60.39% -> 5.19%, RTF 0.0281).
- **CUJ-4**: English TOUCH: 1,000 FUTO Swipe samples (discordance-preserving contingency; improved=13, degraded=5).
- **CUJ-4**: Voice and swipe are balanced 50:50 by character share independently inside each split (zero dev->test leakage).
- **CUJ-4**: Gap noted: QWERTY normal tap typing, spell correction, and bilingual code-switching are not yet inside EIS-v2.
- 全 CUJ 共通: KLM 定数は仮定値（PRD §5.3）。重み $w_c$ は PO 承認済みの方針値。
