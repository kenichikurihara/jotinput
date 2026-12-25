# Tooling Instructions (`tools/`)

Read alongside root [`AGENTS.md`](../AGENTS.md). Covers dictionary builders, corpus calibration, C++ benchmarks, and Mozc evaluation utilities.

## Rules
1. **License Isolation (Strict)**: Keep Wikipedia-derived (CC BY-SA) lexicons and weights strictly isolated from Mozc OSS / Apache-2.0 outputs. Never mix CC BY-SA data into base dictionaries.
2. **Large Assets**: Store downloaded/built binaries under `tools/models/` or `tools/mozc_dict/` (gitignored). Never copy large lexicons into `app/src/main/assets/`.
3. **Python Hygiene**: Prefer Python 3.12 stdlib where practical so scripts run in minimal CI/devbox environments. Format and lint with `ruff` per root [`pyproject.toml`](../pyproject.toml).
4. **Corpus-Driven Calibration**: Dictionary weight calibration must remain reproducible and statistically grounded ([ADR-0002](../docs/adr/0002-anti-anecdotal-corpus-tuning.md)).

## Verification
- `just eval-smoke` (syntax checks)
- Targeted `pytest` / `python3 -m unittest` tests for modified pipeline scripts
