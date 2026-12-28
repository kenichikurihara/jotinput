# JotInput unified command registry (Tool Registry for humans & AI agents).
# Run `just` to list available recipes.

set shell := ["bash", "-euo", "pipefail", "-c"]

# List available commands
default:
    @just --list

# Fast pure-JVM Shared Kernel unit tests (:core-shared)
test-shared:
    ./gradlew :core-shared:test

# Fast contract, Konsist architecture, and CI policy checks
test-contract:
    ./gradlew :core-shared:test testDebugUnitTest \
        --tests "com.example.myasr.ddd.DddArchitectureKonsistTest" \
        --tests "com.example.myasr.GitHubAppUpdateClientTest"

# Fast check for local iteration
check-fast: test-contract lint

# Full JVM unit test suite (includes Punctuation, Alloy, Konsist)
test-unit:
    ./gradlew testDebugUnitTest

# Voice punctuation and instant sentence boundary non-regression suite
test-punctuation:
    ./gradlew testDebugUnitTest --tests "com.example.myasr.JapanesePunctuationEvaluationTest"

# Alloy 6 formal model verification suite
test-alloy:
    ./gradlew testDebugUnitTest --tests "com.example.myasr.formal.AlloyVerificationTest"

# Strict single-fork microbenchmark latency gate (1.0x target budgets)
bench-strict:
    ./gradlew testDebugUnitTest \
        --tests "com.example.myasr.perf.PerformanceBudgetSupportTest" \
        --tests "com.example.myasr.ConnectionMatrixTest" \
        --tests "com.example.myasr.Issue11KanaKanjiAlgorithmicFixTest" \
        --tests "com.example.myasr.EnglishTruecasingEvaluationTest" \
        --tests "com.example.myasr.ImeLatencyAndAsyncTest" \
        --tests "com.example.myasr.LongPhraseConversionTest" \
        --tests "com.example.myasr.NextPhrasePredictorTest" \
        --tests "com.example.myasr.KanaKanjiEngineVoicingTest" \
        --tests "com.example.myasr.JapaneseMorphologicalAnalyzerTest" \
        --tests "com.example.myasr.ColdStartOptimizationBenchmarkTest" \
        -Djotinput.perf.strict=true --rerun-tasks

# Build debug APK
build-debug:
    ./gradlew assembleDebug

# Lightweight syntax, manifest, lint, and policy checks
lint:
    @bash -n deploy.sh download_model.sh scripts/*.sh .githooks/*
    @if python3 -c "import yaml" >/dev/null 2>&1; then \
        python3 -c 'import yaml, glob; [yaml.safe_load(open(f, encoding="utf-8")) for f in ["docs/manifest.yaml"] + glob.glob(".github/workflows/*.yml") + glob.glob(".github/ISSUE_TEMPLATE/*.yml")]; print("YAML OK (PyYAML)")'; \
    else \
        echo "PyYAML not installed; skipping strict YAML parse (CI validates via PyYAML)."; \
    fi
    @if command -v ruff >/dev/null 2>&1; then \
        ruff check scripts/ || true; \
    fi
    @python3 -c 'import pathlib; n=len(pathlib.Path("AGENTS.md").read_text(encoding="utf-8").splitlines()); assert n<=200, f"AGENTS.md too long: {n}"; print(f"AGENTS.md lines: {n}")'

# Smoke check for offline Python eval/tooling scripts (syntax only, fast & hermetic)
eval-smoke:
    @python3 -m py_compile tools/eval/*.py eval/english_voice/*.py eval/futo_swipe/*.py
    @echo "Eval scripts compile cleanly."

# Repository entropy audit (AGENTS.md budget, manifest integrity, skills frontmatter, largest files)
audit-entropy:
    python3 scripts/entropy_audit.py

# Top-line EIS-v1 sanity tests and metrics hierarchy integrity check
test-eis:
    python3 -m unittest discover -s eval/eis -p 'test_*.py'
    python3 scripts/metric_focus.py --check

# Resolve focus metrics/CUJs/guardrails for a feature/context
metric-focus feature:
    python3 scripts/metric_focus.py --feature "{{feature}}"

# Unit tests for local MCP server, entropy auditor, and metric focus router
test-tools:
    python3 -m unittest scripts/test_mcp_jotinput_server.py scripts/test_entropy_audit.py scripts/test_metric_focus.py

# Dual-target ADB deployment and logcat verification (Tier 2 Hardware)
deploy-verify:
    ./deploy.sh --verify

# PR workflow helpers
pr-status:
    ./scripts/pr_ship.sh status

pr-open title:
    ./scripts/pr_ship.sh open --title "{{title}}"

pr-merge:
    ./scripts/pr_ship.sh merge
