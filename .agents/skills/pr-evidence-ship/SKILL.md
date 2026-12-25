---
name: pr-evidence-ship
description: End-to-end procedure for shipping a JotInput PR with a structured Verification Report (Evidence Package), pre-merge CI gate, and post-merge main workflow watch.
---

# PR Evidence & Ship Playbook

Use this playbook to open, verify, merge, and monitor Pull Requests targeting `main`.

## Steps
1. **Ensure topic branch**: Never commit or push directly to `main`.
2. **Run Tier 1 verification**:
   - `just lint`
   - `just test-unit` (or `just test-contract` for contract/docs-only changes)
   - `just build-debug` (when Android/C++/build files changed)
3. **Record Tier 2 hardware status**:
   - If ARCVM + Pixel 10 Pro are attached via ADB: run `./deploy.sh --verify` and verify `logcat` (`MainActivity` + `AsrManager`).
   - If running in a headless/cloud VM without ADB: explicitly state Tier 2 is **Unverified (no ADB devices attached)**.
4. **Open PR with Evidence Package**: Fill `.github/pull_request_template.md` with exact commands, pass counts, and unverified items.
5. **Pre-merge CI gate**: Wait until `Build & Test` is `COMPLETED / SUCCESS` (`gh pr checks <pr> --watch`).
6. **Merge & watch main**: Run `./scripts/pr_ship.sh merge` (squashes, deletes branch, syncs `main`, watches post-merge `Android CI` including `Publish Remote HEAD Prerelease`).
