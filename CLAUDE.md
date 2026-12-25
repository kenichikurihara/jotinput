# CLAUDE.md

This file is a thin compatibility pointer to [`AGENTS.md`](AGENTS.md), which is the **single source of truth** for all AI coding agents in JotInput.

- Read [`AGENTS.md`](AGENTS.md) first, then use [`docs/manifest.yaml`](docs/manifest.yaml) to load only the specs, ADRs, and Alloy models relevant to your task.
- Prefer [`justfile`](justfile) recipes (e.g., `just test-contract`, `just test-unit`, `just lint`, `just build-debug`).
- Never duplicate policy text here; update [`AGENTS.md`](AGENTS.md) or scoped `AGENTS.md` files instead.
