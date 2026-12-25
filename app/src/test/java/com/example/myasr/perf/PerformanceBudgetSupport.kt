package com.example.myasr.perf

import org.junit.Assert.assertTrue

/**
 * Shared wall-clock performance budget helper for JVM unit tests.
 *
 * By default (shared CI runners and virtualized devboxes), assertions apply a
 * [DEFAULT_SHARED_RUNNER_MULTIPLIER] safety margin to prevent false failures from
 * CPU throttling and GC jitter, while emitting a `[PERF-WARN]` log whenever a
 * measurement exceeds the strict target budget.
 *
 * Run with `-Djotinput.perf.strict=true` (or `just bench-strict`) to enforce the
 * exact strict target budgets (`1.0x`) on a single test fork.
 */
object PerformanceBudgetSupport {

    const val PROP_STRICT = "jotinput.perf.strict"
    const val PROP_MULTIPLIER = "jotinput.perf.multiplier"
    const val DEFAULT_SHARED_RUNNER_MULTIPLIER = 4.0

    data class LatencyStats(
        val minMs: Double,
        val medianMs: Double,
        val maxMs: Double,
        val samplesMs: List<Double>
    )

    fun isStrictMode(): Boolean {
        return System.getProperty(PROP_STRICT)?.trim()?.equals("true", ignoreCase = true) == true
    }

    fun budgetMultiplier(): Double {
        if (isStrictMode()) return 1.0
        val override = System.getProperty(PROP_MULTIPLIER)?.trim()?.toDoubleOrNull()
        return if (override != null && override.isFinite() && override > 0.0) {
            override
        } else {
            DEFAULT_SHARED_RUNNER_MULTIPLIER
        }
    }

    fun effectiveBudgetMs(strictBudgetMs: Double): Double {
        return strictBudgetMs * budgetMultiplier()
    }

    fun measureSteadyStateMs(
        warmupRounds: Int,
        measuredRounds: Int,
        beforeRound: () -> Unit = {},
        block: () -> Unit
    ): LatencyStats {
        require(warmupRounds >= 0) { "warmupRounds must be >= 0, was $warmupRounds" }
        require(measuredRounds >= 1) { "measuredRounds must be >= 1, was $measuredRounds" }

        repeat(warmupRounds) {
            beforeRound()
            block()
        }

        val samples = ArrayList<Double>(measuredRounds)
        repeat(measuredRounds) {
            beforeRound()
            val startNs = System.nanoTime()
            block()
            val elapsedMs = (System.nanoTime() - startNs) / 1_000_000.0
            samples.add(elapsedMs)
        }

        val sorted = samples.sorted()
        return LatencyStats(
            minMs = sorted.first(),
            medianMs = sorted[sorted.size / 2],
            maxMs = sorted.last(),
            samplesMs = samples
        )
    }

    fun assertLatencyUnderBudget(
        label: String,
        measuredMs: Double,
        strictBudgetMs: Double,
        details: String = ""
    ) {
        val strict = isStrictMode()
        val mult = budgetMultiplier()
        val effectiveMs = strictBudgetMs * mult
        val detailsSuffix = if (details.isNotBlank()) " [$details]" else ""

        if (!strict && measuredMs >= strictBudgetMs) {
            println(
                "[PERF-WARN] $label: ${"%.3f".format(measuredMs)}ms exceeded strict target " +
                    "${strictBudgetMs}ms (passing under shared-runner guardrail ${effectiveMs}ms; " +
                    "use -D$PROP_STRICT=true for strict mode)$detailsSuffix"
            )
        }

        assertTrue(
            "$label exceeded budget: measured=${"%.3f".format(measuredMs)}ms, " +
                "strictTarget=${strictBudgetMs}ms, effectiveLimit=${effectiveMs}ms " +
                "(strict=$strict, multiplier=$mult)$detailsSuffix",
            measuredMs < effectiveMs
        )
    }

    fun assertSpeedupRatio(
        label: String,
        fastMs: Double,
        slowMs: Double,
        strictMaxRatio: Double,
        relaxedMaxRatio: Double
    ) {
        val strict = isStrictMode()
        val maxRatio = if (strict) strictMaxRatio else relaxedMaxRatio
        val actualRatio = if (slowMs <= 0.0) Double.POSITIVE_INFINITY else fastMs / slowMs

        if (!strict && actualRatio >= strictMaxRatio) {
            println(
                "[PERF-WARN] $label: ratio=${"%.3f".format(actualRatio)} (fast=${fastMs}ms, slow=${slowMs}ms) " +
                    "exceeded strict target $strictMaxRatio (passing under shared-runner guardrail $maxRatio; " +
                    "use -D$PROP_STRICT=true for strict mode)"
            )
        }

        assertTrue(
            "$label ratio exceeded budget: ratio=${"%.3f".format(actualRatio)} " +
                "(fast=${fastMs}ms, slow=${slowMs}ms), strictMaxRatio=$strictMaxRatio, " +
                "effectiveMaxRatio=$maxRatio (strict=$strict)",
            actualRatio < maxRatio
        )
    }
}
