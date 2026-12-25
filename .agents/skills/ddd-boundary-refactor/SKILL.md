---
name: ddd-boundary-refactor
description: Safe procedure for refactoring Bounded Contexts, Shared Kernel, or shrinking God files while preserving DddArchitectureKonsistTest rules and docs/ddd/ sync.
---

# DDD Boundary Refactor Playbook

Use this playbook when splitting large files, moving classes across packages/modules, or editing `shared/`, public context contracts, or `docs/ddd/`.

## Steps
1. **Check boundaries**: Read `docs/ddd/context_map.md` and `docs/ddd/README.md`. Confirm the change respects allowed dependency directions (no `infrastructure`/`presentation` leaks into `domain`/`shared`).
2. **Plan minimal extraction**: Keep package names stable unless explicitly updating callers and `docs/ddd/`. Prefer pure stateless helper extraction with zero behavior change.
3. **Lower the Konsist ratchet**: When shrinking a file tracked in `legacyFileLineCeilings` inside `DddArchitectureKonsistTest.kt`, lower its ceiling in the same PR so the shrinkage is permanently locked in.
4. **Sync docs**: Update `docs/ddd/README.md`, `docs/ddd/context_map.md`, and `docs/manifest.yaml` if module/package layout changed.
5. **Verify**:
   - `just test-unit` (all Konsist, Alloy, and unit tests pass 100%)
   - `just build-debug`
