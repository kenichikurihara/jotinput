---
id: ADR-0005
status: accepted
date: 2026-12-25
contexts: [shared, ime, provisioning]
---

# ADR-0005: Two-Tier Verification & Mandatory Pre-Merge PR CI Gate

## Context
Direct pushes to `main` risk breaking public builds and rolling `main-head` prereleases. Additionally, cloud/headless AI agents cannot always attach physical ADB devices (Pixel 10 Pro / ARCVM).

## Decision
- **Topic-branch + PR workflow**: Never push directly to `main`. Open PRs via `gh pr create --base main` (or `./scripts/pr_ship.sh open`) and require `Android CI` (`Build & Test`) green before merging.
- **CI failure feedback**: Whenever CI fails, add/enhance a local test reproducing the regression.
- **Two-tier verification**:
  - **Tier 1 (Hermetic / Cloud-ready)**: JVM unit tests, Konsist, Alloy, `assembleDebug`, and headless UI tests. Mandatory in every environment.
  - **Tier 2 (Hardware / ADB)**: Dual-target deployment to ARCVM (`arc:5555`) + Pixel 10 Pro via `./deploy.sh --verify` with `logcat`, `screencap`, and `dumpsys window windows`. When running without attached devices, explicitly mark Tier 2 unverified in the PR report instead of silently skipping.

## Enforcement
- `.githooks/pre-push` blocks direct pushes to `refs/heads/main`.
- `GitHubAppUpdateClientTest` enforces that `AGENTS.md` and `GEMINI.md` retain the PR/pre-merge contract.
