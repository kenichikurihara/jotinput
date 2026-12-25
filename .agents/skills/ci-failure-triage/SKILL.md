---
name: ci-failure-triage
description: Protocol for diagnosing GitHub Actions Android CI failures, attributing root cause, adding a local regression test, and verifying the fix before merging.
---

# CI Failure Triage Playbook

Use this playbook whenever `Android CI` (`Build & Test`) or another workflow fails on a PR or `main`.

## Steps
1. **Inspect exact failure**:
   - Run `gh run view <run_id> --log-failed` (or target `--job=<job_id>`).
   - Separate observation (exact failing task/test/line) from hypothesis.
2. **Classify root cause**:
   - Deterministic regression (code/contract/build error) -> fix root cause and **add/enhance a local test** so it reproduces locally before pushing.
   - Environment/transient flake (HTTP 429, shared runner CPU latency jitter) -> confirm with local test + rerun, and note whether the test threshold should be hardened separately.
3. **Never ship blind patches**: Verify the reproducing test fails before the fix and passes after (`just test-unit` / `just test-contract`).
4. **Watch CI green**: Push fix, run `gh pr checks --watch`, and confirm `Build & Test` is green before merging.
