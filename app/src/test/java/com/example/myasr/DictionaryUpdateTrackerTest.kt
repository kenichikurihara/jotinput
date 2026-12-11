package com.example.myasr

import com.example.myasr.context.provisioning.domain.DictUpdateState
import com.example.myasr.context.provisioning.domain.DictionaryStatusInfo
import com.example.myasr.context.provisioning.domain.DictionaryUpdateTracker

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.TimeZone

class DictionaryUpdateTrackerTest {

    @Test
    fun testAllSevenSourcesUsePrebuiltMetadataEndpoints() {
        val sources = DictionaryUpdateTracker.getAllSourceIds()
        assertEquals(7, sources.size)
        assertTrue(DictionaryUpdateTracker.BASE_DICT_ID !in sources)
        for (sourceId in sources) {
            val endpoint = DictionaryUpdateTracker.getPrebuiltMetadataEndpoint(sourceId)
            assertNotNull("Prebuilt metadata endpoint for $sourceId must not be null", endpoint)
            assertTrue(
                "Prebuilt endpoint for $sourceId must be GitHub Releases HTTPS: $endpoint",
                endpoint!!.startsWith("https://github.com/kenichikurihara/jotinput/releases/download/")
            )
            assertTrue(endpoint.endsWith(".json"))
        }
        assertNull(DictionaryUpdateTracker.getPrebuiltMetadataEndpoint(DictionaryUpdateTracker.BASE_DICT_ID))
    }

    @Test
    fun testEvaluateUpdateStateTransitions() {
        val tOct15 = DictionaryUpdateTracker.parseIso8601ToMillis("2026-10-15T00:00:00Z")
        val tNov03 = DictionaryUpdateTracker.parseIso8601ToMillis("2026-11-03T00:00:00Z")
        val tNov08 = DictionaryUpdateTracker.parseIso8601ToMillis("2026-11-08T00:00:00Z")

        // 1. Not installed
        assertEquals(
            DictUpdateState.NOT_INSTALLED,
            DictionaryUpdateTracker.evaluateUpdateState(isInstalled = false, localUpdatedAtMillis = 0L, remoteUpdatedAtMillis = tNov03)
        )

        // 2. Installed, remote unknown (offline)
        assertEquals(
            DictUpdateState.INSTALLED_REMOTE_UNKNOWN,
            DictionaryUpdateTracker.evaluateUpdateState(isInstalled = true, localUpdatedAtMillis = tOct15, remoteUpdatedAtMillis = 0L)
        )

        // 3. Installed, remote is newer -> UPDATE_AVAILABLE
        assertEquals(
            DictUpdateState.UPDATE_AVAILABLE,
            DictionaryUpdateTracker.evaluateUpdateState(isInstalled = true, localUpdatedAtMillis = tOct15, remoteUpdatedAtMillis = tNov03)
        )

        // 4. Installed, local is newer or equal -> UP_TO_DATE
        assertEquals(
            DictUpdateState.UP_TO_DATE,
            DictionaryUpdateTracker.evaluateUpdateState(isInstalled = true, localUpdatedAtMillis = tNov08, remoteUpdatedAtMillis = tNov03)
        )
        assertEquals(
            DictUpdateState.UP_TO_DATE,
            DictionaryUpdateTracker.evaluateUpdateState(isInstalled = true, localUpdatedAtMillis = tNov03, remoteUpdatedAtMillis = tNov03)
        )
    }

    @Test
    fun testFormatComparisonLine() {
        val tOct15 = DictionaryUpdateTracker.parseIso8601ToMillis("2026-10-15T12:00:00Z")
        val tNov03 = DictionaryUpdateTracker.parseIso8601ToMillis("2026-11-03T12:00:00Z")

        val outdatedInfo = DictionaryStatusInfo(
            sourceId = "sudachidict",
            displayName = "SudachiDict",
            isInstalled = true,
            wordCount = 1280000,
            localUpdatedAtMillis = tOct15,
            remoteUpdatedAtMillis = tNov03,
            state = DictUpdateState.UPDATE_AVAILABLE
        )
        assertEquals(
            "端末更新: 2026/10/15  ｜  配信最新: 2026/11/03 (要更新)",
            outdatedInfo.formatComparisonLine()
        )

        val notInstalledInfo = DictionaryStatusInfo(
            sourceId = "jawiki",
            displayName = "Wikipedia",
            isInstalled = false,
            wordCount = 0,
            localUpdatedAtMillis = 0L,
            remoteUpdatedAtMillis = tNov03,
            state = DictUpdateState.NOT_INSTALLED
        )
        assertEquals(
            "端末更新: 未導入  ｜  配信最新: 2026/11/03",
            notInstalledInfo.formatComparisonLine()
        )

        val unpublishedInstalledInfo = DictionaryStatusInfo(
            sourceId = "english_lexicon",
            displayName = "英語拡張",
            isInstalled = true,
            wordCount = 33000,
            localUpdatedAtMillis = tOct15,
            remoteUpdatedAtMillis = 0L,
            state = DictUpdateState.INSTALLED_REMOTE_UNKNOWN,
            isPrebuiltPublished = false
        )
        assertEquals(
            "端末更新: 2026/10/15  ｜  配信状態: 準備中",
            unpublishedInstalledInfo.formatComparisonLine()
        )
    }

    @Test
    fun testPrebuiltMetadataEndpointsPreserveCcBySaSeparation() {
        val jpMeta = "https://github.com/kenichikurihara/jotinput/releases/download/lexicon-jp-latest/jp-lexicon-metadata.json"
        val wikiMeta = "https://github.com/kenichikurihara/jotinput/releases/download/lexicon-jawiki-latest/jawiki-lexicon-metadata.json"
        val enMeta = "https://github.com/kenichikurihara/jotinput/releases/download/lexicon-latest/lexicon-metadata.json"

        for (id in listOf("mozc_general", "sudachidict", "place_names", "personal_names", "emoji_symbols")) {
            assertEquals(jpMeta, DictionaryUpdateTracker.getPrebuiltMetadataEndpoint(id))
        }
        assertEquals(wikiMeta, DictionaryUpdateTracker.getPrebuiltMetadataEndpoint("jawiki"))
        assertEquals(enMeta, DictionaryUpdateTracker.getPrebuiltMetadataEndpoint("english_lexicon"))
        assertNull(DictionaryUpdateTracker.getPrebuiltMetadataEndpoint(DictionaryUpdateTracker.BASE_DICT_ID))
    }

    @Test
    fun testParseLexiconMetadataPublishedMillis() {
        val validJson = """
            {
              "schemaVersion": 1,
              "channel": "jawiki",
              "tag": "lexicon-jawiki-latest",
              "publishedAtMs": 1765315200000
            }
        """.trimIndent()
        assertEquals(1765315200000L, DictionaryUpdateTracker.parseLexiconMetadataPublishedMillis(validJson))
        assertEquals(0L, DictionaryUpdateTracker.parseLexiconMetadataPublishedMillis("{}"))
        assertEquals(0L, DictionaryUpdateTracker.parseLexiconMetadataPublishedMillis("""{"publishedAtMs": 0}"""))
    }

    @Test
    fun testParsePrebuiltChannelMetadataFiltersPartialAssetsSafely() {
        val ts = 1765315200000L
        val partialJson = """
            {
              "schemaVersion": 1,
              "channel": "jp",
              "tag": "lexicon-jp-latest",
              "notes": "escaped \"quote\" and {braces} before assets",
              "publishedAtMs": $ts,
              "assets": {
                "sudachidict": {
                  "asset": "dict_sudachidict.bin.gz",
                  "sha256": "deadbeef",
                  "extra": { "nested": "ignored" }
                },
                "emoji_symbols": {
                  "asset": "dict_emoji_symbols.bin.gz",
                  "sha256": "cafebabe"
                }
              }
            }
        """.trimIndent()

        val parsed = DictionaryUpdateTracker.parsePrebuiltChannelMetadata(partialJson)
        assertEquals(ts, parsed.publishedAtMs)
        assertEquals(setOf("sudachidict", "emoji_symbols"), parsed.assetSourceIds)
        assertEquals(ts, parsed.publishedMillisForSource("sudachidict"))
        assertEquals(ts, parsed.publishedMillisForSource("emoji_symbols"))
        assertEquals(0L, parsed.publishedMillisForSource("place_names"))
        assertEquals(0L, parsed.publishedMillisForSource("asset"))
        assertEquals(0L, parsed.publishedMillisForSource("sha256"))

        // Empty assets block must yield 0L for all sources
        val emptyAssets = DictionaryUpdateTracker.parsePrebuiltChannelMetadata(
            """{"publishedAtMs": $ts, "assets": {}}"""
        )
        assertEquals(emptySet<String>(), emptyAssets.assetSourceIds)
        assertEquals(0L, emptyAssets.publishedMillisForSource("sudachidict"))

        // Legacy metadata without an assets block falls back to publishedAtMs
        val noAssets = DictionaryUpdateTracker.parsePrebuiltChannelMetadata(
            """{"publishedAtMs": $ts}"""
        )
        assertNull(noAssets.assetSourceIds)
        assertEquals(ts, noAssets.publishedMillisForSource("sudachidict"))
    }

    @Test
    fun testResolveEffectiveRemoteMillisIsStrictPrebuiltOnly() {
        val prebuiltTs = 1765315200000L

        assertEquals(
            prebuiltTs,
            DictionaryUpdateTracker.resolveEffectiveRemoteMillis(prebuiltMillis = prebuiltTs)
        )
        assertEquals(
            0L,
            DictionaryUpdateTracker.resolveEffectiveRemoteMillis(prebuiltMillis = 0L)
        )
        assertEquals(
            0L,
            DictionaryUpdateTracker.resolveEffectiveRemoteMillis(prebuiltMillis = -1L)
        )
    }

    @Test
    fun testParseEnglishLexiconMetadataCaseLexiconGzSchema() {
        val ts = 1796948447781L
        val enJson = """
            {
              "schemaVersion": 1,
              "tag": "lexicon-latest",
              "publishedAtMs": $ts,
              "assets": {
                "caseLexicon": { "name": "english_case_lexicon.tsv", "entryCount": 33112 },
                "caseLexiconGz": { "name": "english_case_lexicon.tsv.gz", "entryCount": 33112 }
              }
            }
        """.trimIndent()
        val parsed = DictionaryUpdateTracker.parsePrebuiltChannelMetadata(enJson)
        assertEquals(ts, parsed.publishedAtMs)
        assertEquals(ts, parsed.publishedMillisForSource("english_lexicon"))
        assertEquals(0L, parsed.publishedMillisForSource("sudachidict"))

        val missingCaseLexicon = DictionaryUpdateTracker.parsePrebuiltChannelMetadata(
            """{"publishedAtMs": $ts, "assets": {"lowerVocabGz": {"name": "foo.txt.gz"}}}"""
        )
        assertEquals(0L, missingCaseLexicon.publishedMillisForSource("english_lexicon"))
    }

    @Test
    fun testSelectBulkDownloadSourceIdsFiltersUnpublishedAndUpToDate() {
        val statuses = listOf(
            DictionaryStatusInfo("mozc_general", "Mozc", isInstalled = false, wordCount = 0, localUpdatedAtMillis = 0L, remoteUpdatedAtMillis = 100L, state = DictUpdateState.NOT_INSTALLED, isPrebuiltPublished = true),
            DictionaryStatusInfo("sudachidict", "Sudachi", isInstalled = true, wordCount = 100, localUpdatedAtMillis = 50L, remoteUpdatedAtMillis = 100L, state = DictUpdateState.UPDATE_AVAILABLE, isPrebuiltPublished = true),
            DictionaryStatusInfo("jawiki", "Wiki", isInstalled = true, wordCount = 100, localUpdatedAtMillis = 100L, remoteUpdatedAtMillis = 100L, state = DictUpdateState.UP_TO_DATE, isPrebuiltPublished = true),
            DictionaryStatusInfo("place_names", "Places", isInstalled = true, wordCount = 100, localUpdatedAtMillis = 100L, remoteUpdatedAtMillis = 0L, state = DictUpdateState.INSTALLED_REMOTE_UNKNOWN, isPrebuiltPublished = true),
            DictionaryStatusInfo("personal_names", "Names", isInstalled = false, wordCount = 0, localUpdatedAtMillis = 0L, remoteUpdatedAtMillis = 0L, state = DictUpdateState.NOT_INSTALLED, isPrebuiltPublished = false),
            DictionaryStatusInfo("english_lexicon", "English", isInstalled = true, wordCount = 100, localUpdatedAtMillis = 50L, remoteUpdatedAtMillis = 100L, state = DictUpdateState.UPDATE_AVAILABLE, isPrebuiltPublished = false)
        )

        val selected = DictionaryUpdateTracker.selectBulkDownloadSourceIds(statuses)
        assertEquals(listOf("mozc_general", "sudachidict"), selected)
    }

    @Test
    fun testParsePrebuiltChannelMetadataIgnoresScoreCachesAndCalibrationModelAsset() {
        val ts = 1796912004848L
        val jpMetaWithScoreCaches = """
            {
              "schemaVersion": 1,
              "channel": "jp",
              "tag": "lexicon-jp-latest",
              "publishedAtMs": $ts,
              "calibrationModelAsset": {
                "name": "calibration_model.json",
                "sha256": "deadbeef"
              },
              "scoreCaches": {
                "mozc_general": {
                  "name": "scores_mozc_general.tsv.gz",
                  "sha256": "cafebabe"
                },
                "jawiki": {
                  "name": "hypothetical_ignored_key.tsv.gz"
                }
              },
              "assets": {
                "sudachidict": {
                  "name": "dict_sudachidict.bin.gz",
                  "sha256": "1111"
                },
                "emoji_symbols": {
                  "name": "dict_emoji_symbols.bin.gz",
                  "sha256": "2222"
                }
              }
            }
        """.trimIndent()

        val parsedJp = DictionaryUpdateTracker.parsePrebuiltChannelMetadata(jpMetaWithScoreCaches)
        assertEquals(ts, parsedJp.publishedAtMs)
        assertEquals(setOf("sudachidict", "emoji_symbols"), parsedJp.assetSourceIds)
        assertEquals(ts, parsedJp.publishedMillisForSource("sudachidict"))
        assertEquals(ts, parsedJp.publishedMillisForSource("emoji_symbols"))
        assertEquals(0L, parsedJp.publishedMillisForSource("mozc_general"))
        assertEquals(0L, parsedJp.publishedMillisForSource("jawiki"))

        val wikiMetaWithScoreCaches = """
            {
              "schemaVersion": 1,
              "channel": "jawiki",
              "tag": "lexicon-jawiki-latest",
              "publishedAtMs": $ts,
              "assets": {
                "jawiki": {
                  "name": "dict_jawiki.bin.gz",
                  "sha256": "3333"
                }
              },
              "scoreCaches": {
                "jawiki": {
                  "name": "scores_jawiki.tsv.gz",
                  "sha256": "4444"
                }
              }
            }
        """.trimIndent()

        val parsedWiki = DictionaryUpdateTracker.parsePrebuiltChannelMetadata(wikiMetaWithScoreCaches)
        assertEquals(ts, parsedWiki.publishedAtMs)
        assertEquals(setOf("jawiki"), parsedWiki.assetSourceIds)
        assertEquals(ts, parsedWiki.publishedMillisForSource("jawiki"))
        assertEquals(0L, parsedWiki.publishedMillisForSource("sudachidict"))
    }
}
