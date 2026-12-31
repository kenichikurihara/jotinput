package com.example.myasr.context.kanakanji.domain

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.BeforeClass
import org.junit.Test
import java.io.File

class ContextPosResolverTest {

    companion object {
        private lateinit var engine: KanaKanjiEngine

        private fun resolveRepoFile(relPath: String): File {
            val candidates = listOf(
                File(relPath),
                File("../$relPath"),
                File(relPath.removePrefix("app/"))
            )
            return candidates.firstOrNull { it.exists() }
                ?: error("Required test fixture not found: $relPath (cwd=${System.getProperty("user.dir")})")
        }

        @JvmStatic
        @BeforeClass
        fun setUpClass() {
            engine = KanaKanjiEngine(null)
            engine.predictor = NextPhrasePredictor(null)

            resolveRepoFile("app/src/test/resources/mozc/base_dictionary.tsv").inputStream().use {
                engine.initializeWithStream(it)
            }
            val conn = requireNotNull(
                ConnectionMatrix.loadFromBinaryFile(resolveRepoFile("app/src/main/assets/mozc/connection_data.bin"))
            )
            engine.setConnectionMatrix(conn)

            val sysDictFile = resolveRepoFile("app/src/test/resources/mozc/system_dictionary.bin")
            val mmapDict = requireNotNull(MmapDictionary.loadFromFile(sysDictFile))
            engine.attachMmapDictionaryForTesting("mozc_general", mmapDict)
        }
    }

    @Test
    fun `canonical particle RIDs override poisoned first-seen base_dictionary entries`() {
        assertEquals(433, engine.resolveContextRid("の"))
        assertEquals(369, engine.resolveContextRid("が"))
        assertEquals(372, engine.resolveContextRid("に"))
        assertEquals(370, engine.resolveContextRid("で"))
        assertEquals(371, engine.resolveContextRid("と"))
        assertEquals(368, engine.resolveContextRid("から"))
    }

    @Test
    fun `lookupSurfaceRid extracts trailing canonical particle before suffix matching`() {
        assertEquals(433, engine.lookupSurfaceRid("剣士たちの"))
        assertEquals(379, engine.lookupSurfaceRid("新聞を"))
        assertEquals(283, engine.lookupSurfaceRid("今日は"))
    }

    @Test
    fun `SurfacePosIndex retains lowest-cost RID LID and reading regardless of insertion order`() {
        val index = ContextPosResolver.SurfacePosIndex()
        index.record("きしゃ", "記者", cost = 8000, lid = 1924, rid = 1924)
        index.record("きしゃ", "記者", cost = 2500, lid = 1851, rid = 1851)
        index.record("きしゃ", "記者", cost = 6000, lid = 1999, rid = 1999)

        assertEquals(1851, index.resolveContextRid("記者"))
        assertEquals(1851, index.lookupLeadingLid("記者"))
        assertEquals("きしゃ", index.inferReading("記者"))

        val indexRev = ContextPosResolver.SurfacePosIndex()
        indexRev.record("きしゃ", "記者", cost = 2500, lid = 1851, rid = 1851)
        indexRev.record("きしゃ", "記者", cost = 8000, lid = 1924, rid = 1924)
        assertEquals(1851, indexRev.resolveContextRid("記者"))
        assertEquals(1851, indexRev.lookupLeadingLid("記者"))
    }

    @Test
    fun `context particle transition fixes chimeric Viterbi paths on real corpus phrases`() {
        val cases = listOf(
            Triple("新聞の", "きしゃ", "記者"),
            Triple("クーポンの", "ないようは", "内容は"),
            Triple("ドットの", "だいがめん", "大画面"),
            Triple("グローバル企業との", "きょうそうは", "競争は"),
            Triple("年末年始の", "きゅうしんびは", "休診日は")
        )
        for ((ctx, yomi, expectedTop1) in cases) {
            engine.clearHistory()
            val cands = engine.getBaseCandidates(yomi, contextPrefix = ctx)
            assertTrue("Expected non-empty candidates for ctx='$ctx', yomi='$yomi'", cands.isNotEmpty())
            assertEquals(
                "For ctx='$ctx', yomi='$yomi', top 5 were ${cands.take(5).map { it.surface }}",
                expectedTop1,
                cands.first().surface
            )
        }
    }

    @Test
    fun `dynamic multi-bunsetsu tail rollout rejects ungrammatical stems while keeping grammatical ones`() {
        val badPairs = listOf(
            "いう" to "言うています",
            "また" to "待たています",
            "よく" to "良くています",
            "なかでも" to "中でもです"
        )
        for ((reading, forbiddenSurface) in badPairs) {
            val surfaces = engine.getBaseCandidates(reading, "").map { it.surface }
            assertFalse(
                "Ungrammatical chunk '$forbiddenSurface' must not be emitted for '$reading': ${surfaces.take(12)}",
                forbiddenSurface in surfaces
            )
        }

        val mukaSurfaces = engine.getBaseCandidates("むかっ", "").map { it.surface }
        assertTrue(
            "Expected grammatical '向かっています' for 'むかっ', got: ${mukaSurfaces.take(12)}",
            "向かっています" in mukaSurfaces
        )

        val eigaSurfaces = engine.getBaseCandidates("えいが", "").map { it.surface }
        assertTrue(
            "Expected grammatical '映画です' for 'えいが', got: ${eigaSurfaces.take(12)}",
            "映画です" in eigaSurfaces
        )

        val tourokuSurfaces = engine.getBaseCandidates("とうろく", "").map { it.surface }
        assertTrue(
            "Expected grammatical '登録します' or '登録しました' for 'とうろく', got: ${tourokuSurfaces.take(12)}",
            "登録します" in tourokuSurfaces || "登録しました" in tourokuSurfaces
        )
    }
}
