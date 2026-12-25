# Evaluation Suites Instructions (`eval/`)

Read alongside root [`AGENTS.md`](../AGENTS.md) and [`docs/evaluation_suites_and_methods.md`](../docs/evaluation_suites_and_methods.md).

## Rules
1. **North Star Metric**: Align offline evaluations with **EIS (Effective Input Speed)** defined in [`docs/prd_top_level.md`](../docs/prd_top_level.md).
2. **Reproducibility**: Never overwrite reference golden datasets or historical baseline JSONs without documenting the dataset version and rationale in the PR.
3. **Voice Punctuation Guard**: Changes affecting spoken punctuation evaluation must stay aligned with [`docs/punctuation_and_voice_boundary_evaluation_criteria.md`](../docs/punctuation_and_voice_boundary_evaluation_criteria.md).
4. **Python Hygiene**: Follow root [`pyproject.toml`](../pyproject.toml) rules (`ruff`).

## Verification
- `just eval-smoke`
- See `.agents/skills/myasr-eval/SKILL.md` for full evaluation playbooks
