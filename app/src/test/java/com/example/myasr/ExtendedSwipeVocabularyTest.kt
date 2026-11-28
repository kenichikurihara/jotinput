package com.example.myasr

import com.example.myasr.context.english.domain.BayesianCaseRanker
import com.example.myasr.context.english.domain.EnglishCaseModel
import com.example.myasr.context.english.domain.InputFieldCapPolicy
import com.example.myasr.context.english.domain.SwipeVocabularyJudgement
import com.example.myasr.context.english.infrastructure.SwipeAdaptiveCacheRepository
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.nio.file.Files

class ExtendedSwipeVocabularyTest {

    @After
    fun tearDown() {
        EnglishCaseModel.reloadWithOtaOverlay(null)
    }

    @Test
    fun `DMN SwipeExtendedPass2TriggerPolicy enforces zero-cost gate and skips missing lexicon`() {
        val noLex = SwipeVocabularyJudgement.tracePass2Trigger(
            hasExtendedLexicon = false,
            bestBaseCtcLogProb = -15.0f
        )
        assertEquals("SWIPE_EXT_R1", noLex.selectedRuleId)
        assertEquals(SwipeVocabularyJudgement.Pass2TriggerAction.SKIP_NO_LEXICON, noLex.result.decision)

        val confidentBase = SwipeVocabularyJudgement.tracePass2Trigger(
            hasExtendedLexicon = true,
            bestBaseCtcLogProb = -0.10f
        )
        assertEquals("SWIPE_EXT_R2", confidentBase.selectedRuleId)
        assertEquals(SwipeVocabularyJudgement.Pass2TriggerAction.SKIP_BASE_CONFIDENT, confidentBase.result.decision)

        val oovTrace = SwipeVocabularyJudgement.tracePass2Trigger(
            hasExtendedLexicon = true,
            bestBaseCtcLogProb = -8.40f
        )
        assertEquals("SWIPE_EXT_DEFAULT", oovTrace.selectedRuleId)
        assertEquals(SwipeVocabularyJudgement.Pass2TriggerAction.RUN_EXTENDED_PASS2, oovTrace.result.decision)
    }

    @Test
    fun `DMN SwipeAdaptiveCacheAdmissionPolicy enforces privacy, typo guard, and base isolation`() {
        val sensitive = SwipeVocabularyJudgement.traceAdaptiveCacheAdmission(
            SwipeVocabularyJudgement.AdaptiveCacheAdmissionInput(
                isSensitiveOrPasswordField = true,
                isValidSwipeToken = true,
                isExplicitUserDictWord = false,
                isAlreadyInBase32kVocab = false,
                isKnownInExtendedLexicon = false,
                commitSource = SwipeVocabularyJudgement.SwipeLearnSource.TAP_CANDIDATE_SELECTED,
                observedCount = 3
            )
        )
        assertEquals("SWIPE_CACHE_R1", sensitive.selectedRuleId)
        assertEquals(
            SwipeVocabularyJudgement.AdaptiveCacheAdmissionAction.REJECT_SENSITIVE_OR_BYPASS,
            sensitive.result.decision
        )

        val invalid = SwipeVocabularyJudgement.judgeAdaptiveCacheAdmission(
            SwipeVocabularyJudgement.AdaptiveCacheAdmissionInput(
                isSensitiveOrPasswordField = false,
                isValidSwipeToken = false,
                isExplicitUserDictWord = false,
                isAlreadyInBase32kVocab = false,
                isKnownInExtendedLexicon = false,
                commitSource = SwipeVocabularyJudgement.SwipeLearnSource.TAP_CANDIDATE_SELECTED,
                observedCount = 1
            )
        )
        assertEquals(SwipeVocabularyJudgement.AdaptiveCacheAdmissionAction.REJECT_INVALID_TOKEN, invalid.decision)

        val userDict = SwipeVocabularyJudgement.judgeAdaptiveCacheAdmission(
            SwipeVocabularyJudgement.AdaptiveCacheAdmissionInput(
                isSensitiveOrPasswordField = false,
                isValidSwipeToken = true,
                isExplicitUserDictWord = true,
                isAlreadyInBase32kVocab = false,
                isKnownInExtendedLexicon = false,
                commitSource = SwipeVocabularyJudgement.SwipeLearnSource.TAP_CANDIDATE_SELECTED,
                observedCount = 1
            )
        )
        assertEquals(SwipeVocabularyJudgement.AdaptiveCacheAdmissionAction.SKIP_COVERED_BY_USER_DICT, userDict.decision)

        val base32k = SwipeVocabularyJudgement.judgeAdaptiveCacheAdmission(
            SwipeVocabularyJudgement.AdaptiveCacheAdmissionInput(
                isSensitiveOrPasswordField = false,
                isValidSwipeToken = true,
                isExplicitUserDictWord = false,
                isAlreadyInBase32kVocab = true,
                isKnownInExtendedLexicon = true,
                commitSource = SwipeVocabularyJudgement.SwipeLearnSource.TAP_CANDIDATE_SELECTED,
                observedCount = 1
            )
        )
        assertEquals(SwipeVocabularyJudgement.AdaptiveCacheAdmissionAction.SKIP_COVERED_BY_BASE_VOCAB, base32k.decision)

        val singleRawTypo = SwipeVocabularyJudgement.judgeAdaptiveCacheAdmission(
            SwipeVocabularyJudgement.AdaptiveCacheAdmissionInput(
                isSensitiveOrPasswordField = false,
                isValidSwipeToken = true,
                isExplicitUserDictWord = false,
                isAlreadyInBase32kVocab = false,
                isKnownInExtendedLexicon = false,
                commitSource = SwipeVocabularyJudgement.SwipeLearnSource.TAP_SPACE_COMMITTED,
                observedCount = 1
            )
        )
        assertEquals(
            SwipeVocabularyJudgement.AdaptiveCacheAdmissionAction.DEFER_UNVERIFIED_SINGLE_TYPO_GUARD,
            singleRawTypo.decision
        )

        val repeatedRaw = SwipeVocabularyJudgement.judgeAdaptiveCacheAdmission(
            SwipeVocabularyJudgement.AdaptiveCacheAdmissionInput(
                isSensitiveOrPasswordField = false,
                isValidSwipeToken = true,
                isExplicitUserDictWord = false,
                isAlreadyInBase32kVocab = false,
                isKnownInExtendedLexicon = false,
                commitSource = SwipeVocabularyJudgement.SwipeLearnSource.TAP_SPACE_COMMITTED,
                observedCount = 2
            )
        )
        assertEquals(SwipeVocabularyJudgement.AdaptiveCacheAdmissionAction.ADMIT_TO_ADAPTIVE_CACHE, repeatedRaw.decision)
    }

    @Test
    fun `token validation and URL or code extraction filters noise cleanly`() {
        assertTrue(SwipeVocabularyJudgement.isValidAdaptiveSwipeToken("Anthropic"))
        assertTrue(SwipeVocabularyJudgement.isValidAdaptiveSwipeToken("don't"))
        assertTrue(SwipeVocabularyJudgement.isValidAdaptiveSwipeToken("Wi-Fi"))
        assertTrue(SwipeVocabularyJudgement.isValidAdaptiveSwipeToken("1on1"))
        assertTrue(SwipeVocabularyJudgement.isValidAdaptiveSwipeToken("2FA"))
        assertTrue(SwipeVocabularyJudgement.isValidAdaptiveSwipeToken("K8s"))
        assertTrue(SwipeVocabularyJudgement.isValidAdaptiveSwipeToken("B2B"))
        assertTrue(SwipeVocabularyJudgement.isValidAdaptiveSwipeToken("GPT4"))
        assertFalse(SwipeVocabularyJudgement.isValidAdaptiveSwipeToken("go"))
        assertFalse(SwipeVocabularyJudgement.isValidAdaptiveSwipeToken("v123"))
        assertFalse(SwipeVocabularyJudgement.isValidAdaptiveSwipeToken("12345"))
        assertFalse(SwipeVocabularyJudgement.isValidAdaptiveSwipeToken("2026"))
        assertFalse(SwipeVocabularyJudgement.isValidAdaptiveSwipeToken("SUPERLONGUPPERCASECONST"))

        val extracted = SwipeVocabularyJudgement.extractEnglishTokensForLearning(
            "Use Anthropic & 1on1 K8s via https://tailscale.com/docs user@example.com snake_case foo=bar, ok!"
        )
        assertEquals(listOf("Use", "Anthropic", "1on1", "K8s", "via"), extracted)
    }

    @Test
    fun `DMN SwipeNumberRowRoutingPolicy routes digit-start, digit-end, mid-digit, and pure-alpha safely`() {
        val noRow = SwipeVocabularyJudgement.traceNumberRowRoute(
            hasNumberRow = false,
            startYAlpha = -0.17f,
            endYAlpha = -0.17f,
            minYAlpha = -0.17f
        )
        assertEquals("SWIPE_NUM_ROUTE_R1", noRow.selectedRuleId)
        assertEquals(SwipeVocabularyJudgement.NumberRowRouteAction.ALPHA_ONLY_3ROW, noRow.result.decision)

        val digitStart1on1 = SwipeVocabularyJudgement.traceNumberRowRoute(
            hasNumberRow = true,
            startYAlpha = -0.16f,
            endYAlpha = -0.16f,
            minYAlpha = -0.16f
        )
        assertEquals("SWIPE_NUM_ROUTE_R2", digitStart1on1.selectedRuleId)
        assertEquals(SwipeVocabularyJudgement.NumberRowRouteAction.ALNUM_PRIMARY_4ROW, digitStart1on1.result.decision)

        val digitEndWeb3 = SwipeVocabularyJudgement.traceNumberRowRoute(
            hasNumberRow = true,
            startYAlpha = 0.16f,
            endYAlpha = -0.15f,
            minYAlpha = -0.15f
        )
        assertEquals("SWIPE_NUM_ROUTE_R3", digitEndWeb3.selectedRuleId)
        assertEquals(
            SwipeVocabularyJudgement.NumberRowRouteAction.DUAL_ARBITRATE_4ROW_AND_3ROW,
            digitEndWeb3.result.decision
        )

        val midDigitB2b = SwipeVocabularyJudgement.traceNumberRowRoute(
            hasNumberRow = true,
            startYAlpha = 0.83f,
            endYAlpha = 0.83f,
            minYAlpha = -0.16f
        )
        assertEquals("SWIPE_NUM_ROUTE_R4", midDigitB2b.selectedRuleId)
        assertEquals(
            SwipeVocabularyJudgement.NumberRowRouteAction.DUAL_ARBITRATE_4ROW_AND_3ROW,
            midDigitB2b.result.decision
        )

        val pureAlpha = SwipeVocabularyJudgement.traceNumberRowRoute(
            hasNumberRow = true,
            startYAlpha = 0.45f,
            endYAlpha = 0.52f,
            minYAlpha = -0.04f
        )
        assertEquals("SWIPE_NUM_ROUTE_DEFAULT", pureAlpha.selectedRuleId)
        assertEquals(SwipeVocabularyJudgement.NumberRowRouteAction.ALPHA_ONLY_3ROW, pureAlpha.result.decision)
    }

    @Test
    fun `DMN SwipeAlphaAlnumArbitrationPolicy prioritizes alnum when warranted and protects alpha overshoots`() {
        val noAlnum = SwipeVocabularyJudgement.traceAlphaAlnumArbitration(
            SwipeVocabularyJudgement.AlphaAlnumArbitrationInput(
                hasAlphaCandidate = true,
                hasAlnumCandidate = false,
                startedOnDigit = false,
                isUserOrAdaptiveAlnum = false,
                isCorpusLexiconAlnum = false,
                bestAlphaCtcLogProb = -0.5f,
                bestAlnumCtcLogProb = -99f,
                minYAlpha = -0.12f
            )
        )
        assertEquals("SWIPE_ARB_R1", noAlnum.selectedRuleId)
        assertEquals(SwipeVocabularyJudgement.AlphaAlnumArbitrationAction.PREFER_ALPHA, noAlnum.result.decision)

        val noAlpha = SwipeVocabularyJudgement.traceAlphaAlnumArbitration(
            SwipeVocabularyJudgement.AlphaAlnumArbitrationInput(
                hasAlphaCandidate = false,
                hasAlnumCandidate = true,
                startedOnDigit = false,
                isUserOrAdaptiveAlnum = false,
                isCorpusLexiconAlnum = false,
                bestAlphaCtcLogProb = -99f,
                bestAlnumCtcLogProb = -1.2f,
                minYAlpha = -0.16f
            )
        )
        assertEquals("SWIPE_ARB_R2", noAlpha.selectedRuleId)
        assertEquals(SwipeVocabularyJudgement.AlphaAlnumArbitrationAction.PREFER_ALNUM, noAlpha.result.decision)

        val digitStart = SwipeVocabularyJudgement.traceAlphaAlnumArbitration(
            SwipeVocabularyJudgement.AlphaAlnumArbitrationInput(
                hasAlphaCandidate = true,
                hasAlnumCandidate = true,
                startedOnDigit = true,
                isUserOrAdaptiveAlnum = false,
                isCorpusLexiconAlnum = false,
                bestAlphaCtcLogProb = -0.2f,
                bestAlnumCtcLogProb = -0.8f,
                minYAlpha = -0.16f
            )
        )
        assertEquals("SWIPE_ARB_R3", digitStart.selectedRuleId)
        assertEquals(SwipeVocabularyJudgement.AlphaAlnumArbitrationAction.PREFER_ALNUM, digitStart.result.decision)

        val userDict = SwipeVocabularyJudgement.traceAlphaAlnumArbitration(
            SwipeVocabularyJudgement.AlphaAlnumArbitrationInput(
                hasAlphaCandidate = true,
                hasAlnumCandidate = true,
                startedOnDigit = false,
                isUserOrAdaptiveAlnum = true,
                isCorpusLexiconAlnum = false,
                bestAlphaCtcLogProb = -0.02f,
                bestAlnumCtcLogProb = -2.1f,
                minYAlpha = -0.16f
            )
        )
        assertEquals("SWIPE_ARB_R4", userDict.selectedRuleId)
        assertEquals(
            SwipeVocabularyJudgement.AlphaAlnumArbitrationAction.PREFER_ALNUM_WITH_ALPHA_ALT,
            userDict.result.decision
        )

        val corpusK8s = SwipeVocabularyJudgement.traceAlphaAlnumArbitration(
            SwipeVocabularyJudgement.AlphaAlnumArbitrationInput(
                hasAlphaCandidate = true,
                hasAlnumCandidate = true,
                startedOnDigit = false,
                isUserOrAdaptiveAlnum = false,
                isCorpusLexiconAlnum = true,
                bestAlphaCtcLogProb = -4.1f,
                bestAlnumCtcLogProb = -1.25f,
                minYAlpha = -0.16f
            )
        )
        assertEquals("SWIPE_ARB_R5", corpusK8s.selectedRuleId)
        assertEquals(
            SwipeVocabularyJudgement.AlphaAlnumArbitrationAction.PREFER_ALNUM_WITH_ALPHA_ALT,
            corpusK8s.result.decision
        )

        val protectThe = SwipeVocabularyJudgement.traceAlphaAlnumArbitration(
            SwipeVocabularyJudgement.AlphaAlnumArbitrationInput(
                hasAlphaCandidate = true,
                hasAlnumCandidate = true,
                startedOnDigit = false,
                isUserOrAdaptiveAlnum = false,
                isCorpusLexiconAlnum = false,
                bestAlphaCtcLogProb = -0.01f,
                bestAlnumCtcLogProb = -0.22f,
                minYAlpha = -0.16f
            )
        )
        assertEquals("SWIPE_ARB_R6", protectThe.selectedRuleId)
        assertEquals(
            SwipeVocabularyJudgement.AlphaAlnumArbitrationAction.PREFER_ALPHA_WITH_ALNUM_ALT,
            protectThe.result.decision
        )

        val protectSeries = SwipeVocabularyJudgement.traceAlphaAlnumArbitration(
            SwipeVocabularyJudgement.AlphaAlnumArbitrationInput(
                hasAlphaCandidate = true,
                hasAlnumCandidate = true,
                startedOnDigit = false,
                isUserOrAdaptiveAlnum = false,
                isCorpusLexiconAlnum = false,
                bestAlphaCtcLogProb = -0.82f,
                bestAlnumCtcLogProb = -1.43f,
                minYAlpha = -0.14f
            )
        )
        assertEquals("SWIPE_ARB_R7", protectSeries.selectedRuleId)
        assertEquals(
            SwipeVocabularyJudgement.AlphaAlnumArbitrationAction.PREFER_ALPHA_WITH_ALNUM_ALT,
            protectSeries.result.decision
        )

        val winB2b = SwipeVocabularyJudgement.traceAlphaAlnumArbitration(
            SwipeVocabularyJudgement.AlphaAlnumArbitrationInput(
                hasAlphaCandidate = true,
                hasAlnumCandidate = true,
                startedOnDigit = false,
                isUserOrAdaptiveAlnum = false,
                isCorpusLexiconAlnum = false,
                bestAlphaCtcLogProb = -0.09f,
                bestAlnumCtcLogProb = -1.49f,
                minYAlpha = -0.16f
            )
        )
        assertEquals("SWIPE_ARB_R8", winB2b.selectedRuleId)
        assertEquals(
            SwipeVocabularyJudgement.AlphaAlnumArbitrationAction.PREFER_ALNUM_WITH_ALPHA_ALT,
            winB2b.result.decision
        )

        val fallbackDefault = SwipeVocabularyJudgement.traceAlphaAlnumArbitration(
            SwipeVocabularyJudgement.AlphaAlnumArbitrationInput(
                hasAlphaCandidate = true,
                hasAlnumCandidate = true,
                startedOnDigit = false,
                isUserOrAdaptiveAlnum = false,
                isCorpusLexiconAlnum = false,
                bestAlphaCtcLogProb = -2.0f,
                bestAlnumCtcLogProb = -7.0f,
                minYAlpha = -0.16f
            )
        )
        assertEquals("SWIPE_ARB_DEFAULT", fallbackDefault.selectedRuleId)
        assertEquals(
            SwipeVocabularyJudgement.AlphaAlnumArbitrationAction.PREFER_ALPHA_WITH_ALNUM_ALT,
            fallbackDefault.result.decision
        )
    }

    @Test
    fun `EnglishCaseModel exports extended swipe lexicon with canonical casing, fast skip, and OTA overlay`() {
        val outFile = Files.createTempFile("jotinput_swipe_ext_test_", ".tsv").toFile()
        val otaFile = Files.createTempFile("jotinput_swipe_ota_src_", ".tsv").toFile()
        try {
            val count = EnglishCaseModel.exportSwipeExtendedLexiconIfNeeded(outFile, force = true)
            assertTrue("Expected >= 80,000 pure ASCII extended words, got $count", count >= 80_000)
            val lines = outFile.readLines(Charsets.UTF_8)
            assertTrue(lines.first().startsWith("# jotinput_swipe_ext_v2 count=$count ota=0"))
            assertTrue(lines.any { it.startsWith("tailscale\tTailscale\t") })
            assertTrue(lines.any { it.startsWith("kubernetes\tKubernetes\t") })
            assertTrue(lines.any { it.startsWith("postgresql\tPostgreSQL\t") })
            assertTrue(lines.any { it.startsWith("html5\tHTML5\t") })
            assertTrue(lines.any { it.startsWith("k8s\tk8s\t") })
            assertTrue(lines.any { it.startsWith("v2\tv2\t") })
            assertTrue(lines.any { it.startsWith("ipv6\tIPv6\t") })

            // Header-match fast skip leaves mtime untouched
            val mtimeBefore = outFile.lastModified()
            val skippedCount = EnglishCaseModel.exportSwipeExtendedLexiconIfNeeded(outFile, force = false)
            assertEquals(count, skippedCount)
            assertEquals(mtimeBefore, outFile.lastModified())

            // Adding an OTA overlay updates exported swipe lexicon
            otaFile.writeText("zenotapkg\t3.900\tZenOtaPkg:1.0000\n", Charsets.UTF_8)
            val admitted = EnglishCaseModel.reloadWithOtaOverlay(otaFile)
            assertEquals(1, admitted)

            val updatedCount = EnglishCaseModel.exportSwipeExtendedLexiconIfNeeded(outFile, force = false)
            assertEquals(count + 1, updatedCount)
            val updatedText = outFile.readText(Charsets.UTF_8)
            assertTrue(updatedText.startsWith("# jotinput_swipe_ext_v2 count=$updatedCount ota=1"))
            assertTrue(updatedText.contains("zenotapkg\tZenOtaPkg\t3.900"))
        } finally {
            outFile.delete()
            otaFile.delete()
        }

        val repoRoot = java.io.File("..").canonicalFile.let { parent ->
            if (java.io.File(parent, "settings.gradle.kts").exists()) parent else java.io.File(".").canonicalFile
        }
        val engineFile = java.io.File(
            repoRoot,
            "app/src/main/java/com/example/myasr/context/english/infrastructure/FutoSwipeEngine.kt"
        )
        val engineSrc = engineFile.readText()
        assertTrue(
            "FutoSwipeEngine must export extended lexicon to internal context.filesDir to avoid EACCES on adb-pushed external dir",
            engineSrc.contains("""File(context.filesDir, "futo_swipe_extended_lexicon.tsv")""")
        )
    }

    @Test
    fun `BayesianCaseRanker buildSwipeCandidates preserves Rank 1 and unknown OOV mixed case`() {
        // Low-frequency Rank 1 OOV word must never be overtaken by high-frequency Rank 2 common word
        val tailscaleRanked = BayesianCaseRanker.buildSwipeCandidates(
            swipeCandidates = listOf("Tailscale", "table", "tales"),
            bosProb = 0.0f,
            fieldPolicy = InputFieldCapPolicy.STANDARD,
            isShiftActive = false
        )
        assertEquals("Tailscale", tailscaleRanked.first().surface)
        assertTrue(tailscaleRanked.map { it.surface }.containsAll(listOf("Tailscale", "table", "tales")))

        // Adaptive cache OOV word absent from EnglishCaseModel must keep exact mixed-case spelling
        val adaptiveOov = BayesianCaseRanker.buildSwipeCandidates(
            swipeCandidates = listOf("JotInput", "horrible", "horribly"),
            bosProb = 0.0f,
            fieldPolicy = InputFieldCapPolicy.STANDARD,
            isShiftActive = false
        )
        assertEquals("JotInput", adaptiveOov.first().surface)

        // Sentence-start BOS capitalizes lowercase words and offers dual case option for acronyms when appropriate
        val bosHello = BayesianCaseRanker.buildSwipeCandidates(
            swipeCandidates = listOf("hello", "help"),
            bosProb = 1.0f,
            fieldPolicy = InputFieldCapPolicy.STANDARD,
            isShiftActive = false
        )
        assertEquals("Hello", bosHello.first().surface)

        // Explicit Shift capitalizes common lowercase word
        val shifted = BayesianCaseRanker.buildSwipeCandidates(
            swipeCandidates = listOf("neovim", "moving"),
            bosProb = 0.0f,
            fieldPolicy = InputFieldCapPolicy.STANDARD,
            isShiftActive = true
        )
        assertEquals("Neovim", shifted.first().surface)

        // Bypass mode keeps exact verbatim strings in exact order
        val bypass = BayesianCaseRanker.buildSwipeCandidates(
            swipeCandidates = listOf("hello", "PostgreSQL"),
            bosProb = 1.0f,
            fieldPolicy = InputFieldCapPolicy.BYPASS,
            isShiftActive = false
        )
        assertEquals(listOf("hello", "PostgreSQL"), bypass.map { it.surface })

        // Alphanumeric swipe candidates preserve digits and canonical/mixed casing at BOS and mid-sentence
        val oneOnOneBos = BayesianCaseRanker.buildSwipeCandidates(
            swipeCandidates = listOf("1on1", "1om1"),
            bosProb = 1.0f,
            fieldPolicy = InputFieldCapPolicy.STANDARD,
            isShiftActive = false
        )
        assertEquals("1on1", oneOnOneBos.first().surface)

        val onePasswordMid = BayesianCaseRanker.buildSwipeCandidates(
            swipeCandidates = listOf("1Password", "password"),
            bosProb = 0.0f,
            fieldPolicy = InputFieldCapPolicy.STANDARD,
            isShiftActive = false
        )
        assertEquals("1Password", onePasswordMid.first().surface)

        val html5Mid = BayesianCaseRanker.buildSwipeCandidates(
            swipeCandidates = listOf("HTML5", "html6"),
            bosProb = 0.0f,
            fieldPolicy = InputFieldCapPolicy.STANDARD,
            isShiftActive = false
        )
        assertEquals("HTML5", html5Mid.first().surface)

        val b2bBos = BayesianCaseRanker.buildSwipeCandidates(
            swipeCandidates = listOf("B2B", "b2c"),
            bosProb = 1.0f,
            fieldPolicy = InputFieldCapPolicy.STANDARD,
            isShiftActive = false
        )
        assertEquals("B2B", b2bBos.first().surface)

        val yearMid = BayesianCaseRanker.buildSwipeCandidates(
            swipeCandidates = listOf("2026", "2025"),
            bosProb = 0.0f,
            fieldPolicy = InputFieldCapPolicy.STANDARD,
            isShiftActive = false
        )
        assertEquals("2026", yearMid.first().surface)
    }

    @Test
    fun `SwipeAdaptiveCacheRepository enforces 1-shot typo guard, sensitive exclusion, LRU eviction, and persistence`() {
        val tempDir = Files.createTempDirectory("jotinput_adaptive_cache_test_").toFile()
        val cacheFile = java.io.File(tempDir, SwipeAdaptiveCacheRepository.FILE_NAME)
        val customDictFile = java.io.File(tempDir, "custom_dictionary.json")
        customDictFile.writeText("[{\"word\":\"MyCustomTerm\",\"reading\":\"mycustomterm\"}]", Charsets.UTF_8)
        try {
            val repo = SwipeAdaptiveCacheRepository(storageFile = cacheFile, maxEntries = 3)

            // 1. Sensitive password field never caches
            val sensAct = repo.recordCommittedWord(
                surface = "SecretBrand",
                source = SwipeVocabularyJudgement.SwipeLearnSource.TAP_CANDIDATE_SELECTED,
                isSensitiveOrPasswordField = true,
                isExplicitUserDictWord = false,
                isAlreadyInBase32kVocab = false
            )
            assertEquals(SwipeVocabularyJudgement.AdaptiveCacheAdmissionAction.REJECT_SENSITIVE_OR_BYPASS, sensAct)
            assertEquals(0, repo.getActiveCount())

            // 2. Single raw space tap of unknown word -> deferred (1-shot typo guard)
            val deferAct = repo.recordCommittedWord(
                surface = "tailscalx",
                source = SwipeVocabularyJudgement.SwipeLearnSource.TAP_SPACE_COMMITTED,
                isSensitiveOrPasswordField = false,
                isExplicitUserDictWord = false,
                isAlreadyInBase32kVocab = false
            )
            assertEquals(SwipeVocabularyJudgement.AdaptiveCacheAdmissionAction.DEFER_UNVERIFIED_SINGLE_TYPO_GUARD, deferAct)
            assertEquals(0, repo.getActiveCount())

            // 3. Second commit of unknown word promotes it to active cache
            val promoteAct = repo.recordCommittedWord(
                surface = "Anthropic",
                source = SwipeVocabularyJudgement.SwipeLearnSource.TAP_SPACE_COMMITTED,
                isSensitiveOrPasswordField = false,
                isExplicitUserDictWord = false,
                isAlreadyInBase32kVocab = false
            )
            assertEquals(SwipeVocabularyJudgement.AdaptiveCacheAdmissionAction.DEFER_UNVERIFIED_SINGLE_TYPO_GUARD, promoteAct)
            val promoteAct2 = repo.recordCommittedWord(
                surface = "Anthropic",
                source = SwipeVocabularyJudgement.SwipeLearnSource.TAP_SPACE_COMMITTED,
                isSensitiveOrPasswordField = false,
                isExplicitUserDictWord = false,
                isAlreadyInBase32kVocab = false
            )
            assertEquals(SwipeVocabularyJudgement.AdaptiveCacheAdmissionAction.ADMIT_TO_ADAPTIVE_CACHE, promoteAct2)
            assertEquals(listOf("Anthropic"), repo.getActiveSurfaces())

            // 4. Candidate selection / voice / known extended word admits immediately on 1st shot and resolves canonical case
            repo.recordCommittedWord(
                surface = "tailscale",
                source = SwipeVocabularyJudgement.SwipeLearnSource.TAP_SPACE_COMMITTED,
                isSensitiveOrPasswordField = false,
                isExplicitUserDictWord = false,
                isAlreadyInBase32kVocab = false
            )
            assertTrue(repo.getActiveSurfaces().contains("Tailscale"))

            // 5. Explicit user dict & base 32k words never consume adaptive LRU slots
            val baseSkip = repo.recordCommittedWord(
                surface = "hello",
                source = SwipeVocabularyJudgement.SwipeLearnSource.TAP_CANDIDATE_SELECTED,
                isSensitiveOrPasswordField = false,
                isExplicitUserDictWord = false,
                isAlreadyInBase32kVocab = true
            )
            assertEquals(SwipeVocabularyJudgement.AdaptiveCacheAdmissionAction.SKIP_COVERED_BY_BASE_VOCAB, baseSkip)

            // 6. LRU capacity cap = 3 evicts oldest ("Anthropic") after adding Supabase and Konsist
            val mutated = repo.recordCommittedText(
                text = "Supabase and Konsist with MyCustomTerm https://skip.me",
                source = SwipeVocabularyJudgement.SwipeLearnSource.VOICE_ENGLISH_COMMITTED,
                isSensitiveOrPasswordField = false,
                explicitUserDictSwipeKeys = setOf("mycustomterm"),
                isInBase32kFn = { it == "and" || it == "with" }
            )
            assertTrue(mutated)
            assertEquals(3, repo.getActiveCount())
            assertEquals(listOf("Konsist", "Supabase", "Tailscale"), repo.getActiveSurfaces())

            // 7. Persistence round-trip & isolation from custom_dictionary.json
            val reloaded = SwipeAdaptiveCacheRepository(storageFile = cacheFile, maxEntries = 3)
            assertEquals(listOf("Konsist", "Supabase", "Tailscale"), reloaded.getActiveSurfaces())
            assertTrue(customDictFile.readText(Charsets.UTF_8).contains("MyCustomTerm"))

            // Clearing cache does not affect custom_dictionary.json
            reloaded.clear()
            assertEquals(0, reloaded.getActiveCount())
            assertTrue(customDictFile.readText(Charsets.UTF_8).contains("MyCustomTerm"))
        } finally {
            tempDir.deleteRecursively()
        }
    }
}
