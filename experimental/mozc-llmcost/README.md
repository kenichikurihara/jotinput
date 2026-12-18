# mozc-llmcost (Experimental)

`Qwen3.5-2B`（Apache-2.0）と Mozc OSS 辞書のコストのみから較正した、Mozc / `merge-ut-dictionaries` 互換の単語コスト辞書・オーバーレイです。

## 主な特徴と利点

1. **CC BY-SA（Wikipedia）非依存で同等の変換精度**
   `jawiki` 索引を使わずに、従来の `merge-ut`（permissive 3辞書）と同等の変換精度（Mozc 実機評価で非劣性）を実現しています。CC BY-SA の混入を避けたい配布・ビルド環境でそのまま利用できます。
2. **Mozc 既存候補を押し出しにくい保守的なコスト設計**
   `google/mozc` 実機での検証により、Mozc 公式 Quality Regression（`oss.tsv` / `regression.tsv` および `myoji.tsv` 50,612件）において、既存候補の押し出しによる退行を `merge-ut` 基準より大幅に抑制しています（`myoji.tsv`: `82.16%` vs `79.84%`）。
3. **既存ビルド手順にそのまま組み込み可能**
   - **5列 TSV (`mozcdic-llmcost-*.txt.bz2`)**: Mozc の `dictionary*.txt` へ追記してそのままビルド可能
   - **オーバーレイ TSV (`mozc-llmcost-overlay-*.tsv.gz`)**: 既存の `merge-ut` 出力のコスト列だけを差し替え可能

> **検証範囲の注記**: `google/mozc` 実機上の汎用文節・長文ベンチマークでは、上流 `merge-ut` コストに対して**非劣性（統計的有意差なし）**であり、上流を精度で上回るものではありません。主な価値は **CC BY-SA 非依存の代替コスト** と **公式回帰テスト（特に苗字候補保持）における低退行性** にあります。

## 検証済み生成パラメータ・関連ドキュメント

- **エクスポータ CLI**: [`tools/export_mozc_llmcost.py`](../../tools/export_mozc_llmcost.py)
  - P1-v3 検証済み設定: `--cost-floor 7700 --cost-offset 1300`（`max_cost_ceiling = 14000`）
  - ライセンス分離: `jp` チャネル（permissive）と `jawiki` チャネル（CC BY-SA）を厳格に分離
- **Mozc 実機評価レポート（P1-v3 `GO`, Run `49752604369`）**: [`docs/report_mozc_native_evaluation.md`](../../docs/report_mozc_native_evaluation.md)
- **エクスポータ設計書**: [`docs/design_mozc_llmcost_exporter.md`](../../docs/design_mozc_llmcost_exporter.md)
- **コミュニティ公開計画**: [`docs/plan_mozc_community_weight_publication.md`](../../docs/plan_mozc_community_weight_publication.md)
