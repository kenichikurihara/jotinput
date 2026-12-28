# EIS-v2 ベースラインレポート

> 自動生成: `python3 eval/eis/run_eis.py --report`。定義は [`prd_top_level.md`](prd_top_level.md)。
> **EIS-v1 からの主要改善**: CUJ-2 ハードコード予測水増しの撤廃・実エンジン 400 件ゼロリーク統合・
> 本番固定パラメータ (`alpha=0.00`) への一致・ペアード SLM OFF アブレーション復旧・CUJ-3 4バケット均衡化・
> Swipe 改善/劣化ペア保持・分割内スケーリング（dev→test リーク排除）。**EIS-v1 の数値とは直接比較不可。**

## 1. ヘッドライン（凍結 test 分割, bootstrap B=1000）

**EIS = 112.5 文字/分**（95% CI 105.3 – 120.1）

| CUJ | 重み | EIS_c (文字/分) | 95% CI | dev EIS_c | n (test) | 状態 |
| :--- | :---: | :---: | :---: | :---: | :---: | :--- |
| CUJ-1 | 0.40 | 203.7 | 192.4 – 215.4 | 211.9 | 123 | OK |
| CUJ-2 | 0.35 | 65.3 | 60.0 – 70.9 | 63.6 | 289 | OK |
| CUJ-3 | 0.15 | 119.4 | 95.5 – 159.3 | 126.4 | 235 | OK |
| CUJ-4 | 0.10 | 330.4 | 304.9 – 358.3 | 331.6 | 399 | OK |

dev 分割の全体 EIS = 112.7（参考。チューニングは dev のみで行う）。

## 2. アブレーション（EIS の感度確認）

| 変更 | 全体 EIS | Δ | Δ 95% CI |
| :--- | :---: | :---: | :---: |
| 予測候補なし (CUJ-2: 変換のみ) | 109.4 | -3.10 | -4.31 … -2.15 |
| 予測/変換 SLM OFF (CUJ-2: Mozc 単体) | 115.4 | +2.83 | +0.48 … +5.83 |
| ユーザー辞書・修正学習なし (CUJ-3) | 109.5 | -3.05 | -4.74 … -0.86 |
| Swipe ContextLM OFF (CUJ-4: 空間モデルのみ) | 112.5 | -0.01 | -0.03 … +0.00 |
| 音声に辞書バイアス適用 (CUJ-1: hybrid) | 112.4 | -0.12 | -0.43 … +0.13 |

### 2.1 辞書登録の効果は「登録語の再利用回数」の仮定に依存する

| 再利用回数 n | EIS_3 辞書あり | EIS_3 辞書なし | 全体 EIS 辞書あり | 全体 EIS 辞書なし | delta |
| :---: | :---: | :---: | :---: | :---: | :---: |
| 1 | 72.6 | 99.7 | 103.2 | 109.5 | +6.33 |
| 3 | 119.4 | 99.7 | 112.5 | 109.5 | -3.05 |
| 5 | 137.0 | 99.7 | 114.6 | 109.5 | -5.14 |
| 7 | 146.3 | 99.7 | 115.5 | 109.5 | -6.06 |
| 10 | 154.1 | 99.7 | 116.2 | 109.5 | -6.76 |
| 20 | 164.3 | 99.7 | 117.1 | 109.5 | -7.58 |

## 3. 診断内訳（ITN / 句読点）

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
- **CUJ-2**: live_corpus: 400 zero-leakage stratified items (200 dev / 200 test) from tools/eval_dataset_10000.jsonl x tools/mozc_eval/splits.json via live JVM KanaKanjiEngine + NextPhrasePredictor (50% char share per split).
- **CUJ-2**: slm_rerank: 99 paired Mozc-baseline vs SLM-rerank items from eval/slm_mandatory_rerank_eval_results.json (30% char share per split; powers real no_slm ablation).
- **CUJ-2**: lm_first: 227 items scored with production constants (alpha=0.00, lambda_obs=0.50, gamma_user=3.00, eps=0.05); fabricated half-prefix shortcut removed (20% char share per split).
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
