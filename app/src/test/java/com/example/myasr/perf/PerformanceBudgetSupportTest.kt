package com.example.myasr.perf

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class PerformanceBudgetSupportTest {

    private fun withProps(strict: String? = null, multiplier: String? = null, block: () -> Unit) {
        val prevStrict = System.getProperty(PerformanceBudgetSupport.PROP_STRICT)
        val prevMult = System.getProperty(PerformanceBudgetSupport.PROP_MULTIPLIER)
        try {
            if (strict == null) {
                System.clearProperty(PerformanceBudgetSupport.PROP_STRICT)
            } else {
                System.setProperty(PerformanceBudgetSupport.PROP_STRICT, strict)
            }
            if (multiplier == null) {
                System.clearProperty(PerformanceBudgetSupport.PROP_MULTIPLIER)
            } else {
                System.setProperty(PerformanceBudgetSupport.PROP_MULTIPLIER, multiplier)
            }
            block()
        } finally {
            if (prevStrict == null) {
                System.clearProperty(PerformanceBudgetSupport.PROP_STRICT)
            } else {
                System.setProperty(PerformanceBudgetSupport.PROP_STRICT, prevStrict)
            }
            if (prevMult == null) {
                System.clearProperty(PerformanceBudgetSupport.PROP_MULTIPLIER)
            } else {
                System.setProperty(PerformanceBudgetSupport.PROP_MULTIPLIER, prevMult)
            }
        }
    }

    @Test
    fun `multiplier defaults to shared runner margin and respects strict and custom overrides`() {
        withProps(strict = null, multiplier = null) {
            assertFalse(PerformanceBudgetSupport.isStrictMode())
            assertEquals(4.0, PerformanceBudgetSupport.budgetMultiplier(), 0.0001)
            assertEquals(40.0, PerformanceBudgetSupport.effectiveBudgetMs(10.0), 0.0001)
        }
        withProps(strict = "true", multiplier = "10.0") {
            assertTrue(PerformanceBudgetSupport.isStrictMode())
            assertEquals(1.0, PerformanceBudgetSupport.budgetMultiplier(), 0.0001)
            assertEquals(10.0, PerformanceBudgetSupport.effectiveBudgetMs(10.0), 0.0001)
        }
        withProps(strict = "false", multiplier = "2.5") {
            assertFalse(PerformanceBudgetSupport.isStrictMode())
            assertEquals(2.5, PerformanceBudgetSupport.budgetMultiplier(), 0.0001)
            assertEquals(25.0, PerformanceBudgetSupport.effectiveBudgetMs(10.0), 0.0001)
        }
    }

    @Test
    fun `measureSteadyStateMs executes warmup and measured rounds and orders stats`() {
        var beforeCalls = 0
        var blockCalls = 0
        val stats = PerformanceBudgetSupport.measureSteadyStateMs(
            warmupRounds = 3,
            measuredRounds = 5,
            beforeRound = { beforeCalls++ },
            block = { blockCalls++ }
        )
        assertEquals(8, beforeCalls)
        assertEquals(8, blockCalls)
        assertEquals(5, stats.samplesMs.size)
        assertTrue(stats.minMs <= stats.medianMs)
        assertTrue(stats.medianMs <= stats.maxMs)
    }

    @Test
    fun `assertLatencyUnderBudget enforces relaxed vs strict limits`() {
        withProps(strict = null, multiplier = null) {
            // 15ms exceeds strict 10ms, passes relaxed 40ms
            PerformanceBudgetSupport.assertLatencyUnderBudget("relaxed-ok", 15.0, 10.0)

            var failed = false
            try {
                PerformanceBudgetSupport.assertLatencyUnderBudget("relaxed-fail", 45.0, 10.0)
            } catch (_: AssertionError) {
                failed = true
            }
            assertTrue("Expected failure when exceeding relaxed limit", failed)
        }

        withProps(strict = "true", multiplier = null) {
            var failed = false
            try {
                PerformanceBudgetSupport.assertLatencyUnderBudget("strict-fail", 15.0, 10.0)
            } catch (_: AssertionError) {
                failed = true
            }
            assertTrue("Expected failure when exceeding strict limit in strict mode", failed)
        }
    }

    @Test
    fun `assertSpeedupRatio enforces relaxed vs strict ratio limits`() {
        withProps(strict = null, multiplier = null) {
            PerformanceBudgetSupport.assertSpeedupRatio(
                label = "parallel-ok",
                fastMs = 60.0,
                slowMs = 100.0,
                strictMaxRatio = 0.5,
                relaxedMaxRatio = 0.75
            )
            var failed = false
            try {
                PerformanceBudgetSupport.assertSpeedupRatio(
                    label = "parallel-fail",
                    fastMs = 80.0,
                    slowMs = 100.0,
                    strictMaxRatio = 0.5,
                    relaxedMaxRatio = 0.75
                )
            } catch (_: AssertionError) {
                failed = true
            }
            assertTrue("Expected failure when ratio exceeds relaxed limit", failed)
        }

        withProps(strict = "true", multiplier = null) {
            var failed = false
            try {
                PerformanceBudgetSupport.assertSpeedupRatio(
                    label = "parallel-strict-fail",
                    fastMs = 60.0,
                    slowMs = 100.0,
                    strictMaxRatio = 0.5,
                    relaxedMaxRatio = 0.75
                )
            } catch (_: AssertionError) {
                failed = true
            }
            assertTrue("Expected failure when ratio exceeds strict limit", failed)
        }
    }

    @Test
    fun `timing unit tests must use PerformanceBudgetSupport instead of raw latency assertions`() {
        val candidates = listOf(
            File("src/test/java/com/example/myasr"),
            File("app/src/test/java/com/example/myasr")
        )
        val testRoot = candidates.firstOrNull { it.isDirectory }
            ?: throw IllegalStateException("Cannot locate test root from ${System.getProperty("user.dir")}")

        val rawAssertRegex = Regex(
            """assertTrue\([^)]*\b(elapsedMs|medianMs|avgMs|avgMicros|minMs|minPrefixMs|medianPrefixMs|minTypoMs|medianTypoMs|warmTimes\.average\(\))\s*<"""
        )
        val excluded = setOf("PerformanceBudgetSupport.kt", "PerformanceBudgetSupportTest.kt")
        val offenders = mutableListOf<String>()

        testRoot.walkTopDown()
            .filter { it.isFile && it.extension == "kt" && it.name !in excluded }
            .forEach { file ->
                val text = file.readText(Charsets.UTF_8)
                if (text.contains("System.nanoTime") || text.contains("measureNanoTime")) {
                    text.lines().forEachIndexed { idx, line ->
                        if (rawAssertRegex.containsMatchIn(line)) {
                            offenders.add("${file.relativeTo(testRoot).path}:${idx + 1}: ${line.trim()}")
                        }
                    }
                }
            }

        assertTrue(
            "Found raw wall-clock assertTrue comparisons (use PerformanceBudgetSupport.assertLatencyUnderBudget): $offenders",
            offenders.isEmpty()
        )
    }
}
