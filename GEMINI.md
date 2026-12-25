# GEMINI.md

This file is a thin compatibility pointer to [`AGENTS.md`](AGENTS.md), which is the **single source of truth** for all AI coding agents in JotInput.

- Always follow every contract in [`AGENTS.md`](AGENTS.md) and load task-relevant specs/ADRs on demand via [`docs/manifest.yaml`](docs/manifest.yaml) and [`docs/adr/README.md`](docs/adr/README.md).
- Follow the mandatory topic-branch + Pull Request workflow (`gh pr create --base main ...` or `./scripts/pr_ship.sh open`) and pass the **pre-merge** `Android CI` (`Build & Test`) gate before merging to `main`.
- Never duplicate policy text here; edit [`AGENTS.md`](AGENTS.md) or the relevant scoped `AGENTS.md` / ADR instead.
