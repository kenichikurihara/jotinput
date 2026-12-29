# EIS-v2 ベースラインレポート

> 自動生成: `python3 eval/eis/run_eis.py --report`。定義は [`prd_top_level.md`](prd_top_level.md)。
> **EIS-v1 からの主要改善**: CUJ-2 ハードコード予測水増しの撤廃・実エンジン 400 件ゼロリーク統合・
> 本番固定パラメータ (`alpha=0.00`) への一致・実 JVM ペアード SLM OFF アブレーション（`LiveSlmPairedEvaluationTest`）・
> CUJ-3 4バケット均衡化・Swipe 改善/劣化ペア保持・分割内スケーリング（dev→test リーク排除）。**EIS-v1 の数値とは直接比較不可。**

## 1. ヘッドライン（凍結 test 分割, bootstrap B=1000）

**EIS = 118.5 文字/分**（95% CI 111.8 – 126.3）

| CUJ | 重み | EIS_c (文字/分) | 95% CI | dev EIS_c | n (test) | 状態 |
| :--- | :---: | :---: | :---: | :---: | :---: | :--- |
| CUJ-1 | 0.40 | 203.7 | 192.5 – 216.4 | 211.9 | 123 | OK |
| CUJ-2 | 0.35 | 71.2 | 66.0 – 76.7 | 71.0 | 263 | OK |
| CUJ-3 | 0.15 | 119.4 | 94.6 – 162.1 | 126.4 | 235 | OK |
| CUJ-4 | 0.10 | 330.4 | 305.2 – 356.7 | 331.6 | 399 | OK |

dev 分割の全体 EIS = 120.4（参考。チューニングは dev のみで行う）。

## 2. アブレーション（EIS の感度確認）

| 変更 | 全体 EIS | Δ | Δ 95% CI |
| :--- | :---: | :---: | :---: |
| 予測候補なし (CUJ-2: 変換のみ) | 115.1 | -3.43 | -4.74 … -2.42 |
| 予測/変換 SLM OFF (CUJ-2: Mozc 単体) | 117.4 | -1.08 | -1.69 … -0.54 |
| ユーザー辞書・修正学習なし (CUJ-3) | 115.1 | -3.38 | -5.33 … -1.16 |
| Swipe ContextLM OFF (CUJ-4: 空間モデルのみ) | 118.5 | -0.01 | -0.04 … +0.00 |
| 音声に辞書バイアス適用 (CUJ-1: hybrid) | 118.4 | -0.14 | -0.48 … +0.14 |

### 2.1 辞書登録の効果は「登録語の再利用回数」の仮定に依存する

| 再利用回数 n | EIS_3 辞書あり | EIS_3 辞書なし | 全体 EIS 辞書あり | 全体 EIS 辞書なし | delta |
| :---: | :---: | :---: | :---: | :---: | :---: |
| 1 | 72.6 | 99.7 | 108.1 | 115.1 | +6.98 |
| 3 | 119.4 | 99.7 | 118.5 | 115.1 | -3.38 |
| 5 | 137.0 | 99.7 | 120.8 | 115.1 | -5.70 |
| 7 | 146.3 | 99.7 | 121.9 | 115.1 | -6.72 |
| 10 | 154.1 | 99.7 | 122.6 | 115.1 | -7.50 |
| 20 | 164.3 | 99.7 | 123.5 | 115.1 | -8.42 |

## 3. 診断内訳（ITN / 句読点 / レガシー SLM キャッシュ）

### 3.1 英語音声 ITN 分離診断（test 分割）

| サブセット | n | EIS (文字/分) |
| :--- | :---: | :---: |
| 全体（PnC+ITN 込み） | 89 | 350.7 |
| numbers_dates 除外 | 74 | 432.1 |
| numbers_dates のみ（ITN 影響） | 15 | 184.7 |
| 全体（小文字・記号除去・対称比較） | 89 | 458.6 |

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
- **CUJ-2**: live_corpus: 400 zero-leakage stratified items (200 dev / 200 test) from tools/eval_dataset_10000.jsonl x tools/mozc_eval/splits.json via live JVM KanaKanjiEngine + NextPhrasePredictor (50% char share per split; powers no_prediction ablation).
- **CUJ-2**: live_slm_paired: 227 zero-leakage paired items (non-user_dict) from eval/lm_first_nll_cache.json scored via live JVM KanaKanjiEngine + ConnectionMatrix + DMN SlmInvocationGate + LlmReranker.scoreAndRankPool (alpha=0.00, lambda_obs=0.50, gamma_user=3.00; 50% char share per split; powers no_slm ablation).
- **CUJ-2**: Legacy 2026-10-27 pre-Finding-37 slm_mandatory_rerank_eval_results.json (length-normalized NLL/L, alpha=0.05) retired from headline CUJ-2 and retained under diagnostics with full-8 reconstruction.
- **CUJ-2**: All sub-bucket character shares are balanced independently within each split (zero dev->test leakage).
- **CUJ-3**: Balanced per-split character shares: jp_voice_dict=40%, en_voice_dict=20%, voice_correction=20%, jp_flick_dict=20% (replaces EIS-v1 99.3% voice / 0.7% flick skew).
- **CUJ-3**: Explicit dictionary registration cost 12s amortised over 3 uses (jp_voice_dict, en_voice_dict positives, jp_flick_dict).
- **CUJ-3**: voice_correction (0s registration cost; passive learning from user edits) is rate-reconstructed from eval/voice_correction_eval_results.json Method_D_FullHybrid vs Baseline.
- **CUJ-3**: jp_flick_dict scored with production constants (alpha=0.00, lambda_obs=0.50, gamma_user=3.00, eps=0.05).
- **CUJ-4**: English VOICE: 300 benchmark samples evaluated on NVIDIA Parakeet TDT-CTC 110M (WER 10.26%, RTF 0.0281); ITN-separated diagnostic reported separately.
- **CUJ-4**: English TOUCH: 1,000 FUTO Swipe samples (discordance-preserving contingency; improved=13, degraded=5).
- **CUJ-4**: Voice and swipe are balanced 50:50 by character share independently inside each split (zero dev->test leakage).
- **CUJ-4**: Gap noted: QWERTY normal tap typing, spell correction, and bilingual code-switching are not yet inside EIS-v2.
- 全 CUJ 共通: KLM 定数は仮定値（PRD §5.3）。重み $w_c$ は PO 承認済みの方針値。
