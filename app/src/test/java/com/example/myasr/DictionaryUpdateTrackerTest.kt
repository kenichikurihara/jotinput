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
    fun testParseAtomFeedUpdatedMillis() {
        val sampleAtom = """
            <?xml version="1.0" encoding="UTF-8"?>
            <feed xmlns="http://www.w3.org/2005/Atom" xml:lang="en-US">
              <id>tag:github.com,2008:/utuhiro78/mozcdic-ut-jawiki/commits/main</id>
              <title>Recent Commits to mozcdic-ut-jawiki:main</title>
              <updated>2026-11-03T19:29:10Z</updated>
              <entry>
                <updated>2026-11-03T19:29:10Z</updated>
              </entry>
            </feed>
        """.trimIndent()

        val millis = DictionaryUpdateTracker.parseAtomFeedUpdatedMillis(sampleAtom)
        assertTrue("Expected positive epoch millis, got $millis", millis > 0L)
        val formattedUtc = DictionaryUpdateTracker.formatDateMillis(millis, timeZone = TimeZone.getTimeZone("UTC"))
        assertEquals("2026/11/03", formattedUtc)
    }

    @Test
    fun testParseGistUpdatedMillis() {
        val sampleGistJson = """
            {
              "url": "https://api.github.com/gists/39665c6e7ba6e63d6fe86c4c4b1bbd42",
              "id": "39665c6e7ba6e63d6fe86c4c4b1bbd42",
              "created_at": "2026-10-20T10:00:00Z",
              "updated_at": "2026-10-26T22:18:50Z"
            }
        """.trimIndent()

        val millis = DictionaryUpdateTracker.parseGistUpdatedMillis(sampleGistJson)
        assertTrue("Expected positive epoch millis, got $millis", millis > 0L)
        val formattedUtc = DictionaryUpdateTracker.formatDateMillis(millis, timeZone = TimeZone.getTimeZone("UTC"))
        assertEquals("2026/10/26", formattedUtc)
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
            "端末更新: 2026/10/15  ｜  ネット最新: 2026/11/03 (要更新)",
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
            "端末更新: 未導入  ｜  ネット最新: 2026/11/03",
            notInstalledInfo.formatComparisonLine()
        )
    }

    @Test
    fun testAllEightSourcesHaveRemoteEndpoints() {
        val sources = DictionaryUpdateTracker.getAllSourceIds()
        assertEquals(8, sources.size)
        for (sourceId in sources) {
            val endpoint = DictionaryUpdateTracker.getRemoteCheckEndpoint(sourceId)
            assertNotNull("Endpoint for $sourceId must not be null", endpoint)
            assertTrue("Endpoint for $sourceId must be HTTPS", endpoint!!.startsWith("https://"))
        }
    }

    @Test
    fun testParseHttpDateToMonthlyFloorMillisPreventsDailySpam() {
        val nov12 = DictionaryUpdateTracker.parseHttpDateToMonthlyFloorMillis("Thu, 12 Nov 2026 08:45:10 GMT")
        val nov23 = DictionaryUpdateTracker.parseHttpDateToMonthlyFloorMillis("Mon, 23 Nov 2026 02:02:36 GMT")
        val dec02 = DictionaryUpdateTracker.parseHttpDateToMonthlyFloorMillis("Wed, 02 Dec 2026 01:00:00 GMT")

        assertTrue("Expected positive UTC millis for November date", nov12 > 0L)
        // Same UTC month floors to exact same 1st-of-month timestamp -> no daily notification spam
        assertEquals(nov12, nov23)
        assertEquals("2026/11/01", DictionaryUpdateTracker.formatDateMillis(nov12, timeZone = TimeZone.getTimeZone("UTC")))

        // Month rollover advances remote timestamp -> triggers clean monthly update notification
        assertTrue("Expected December floor > November floor", dec02 > nov23)
        assertEquals("2026/12/01", DictionaryUpdateTracker.formatDateMillis(dec02, timeZone = TimeZone.getTimeZone("UTC")))
    }

    @Test
    fun testPrebuiltMetadataEndpointsPreserveCcBySaSeparation() {
        val jpMeta = "https://github.com/kenichikurihara/jotinput/releases/download/lexicon-jp-latest/jp-lexicon-metadata.json"
        val wikiMeta = "https://github.com/kenichikurihara/jotinput/releases/download/lexicon-jawiki-latest/jawiki-lexicon-metadata.json"

        for (id in listOf("mozc_general", "sudachidict", "place_names", "personal_names", "emoji_symbols")) {
            assertEquals(jpMeta, DictionaryUpdateTracker.getPrebuiltMetadataEndpoint(id))
        }
        assertEquals(wikiMeta, DictionaryUpdateTracker.getPrebuiltMetadataEndpoint("jawiki"))
        assertNull(DictionaryUpdateTracker.getPrebuiltMetadataEndpoint(DictionaryUpdateTracker.BASE_DICT_ID))
        assertNull(DictionaryUpdateTracker.getPrebuiltMetadataEndpoint("english_lexicon"))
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
    fun testOption1ResolveEffectiveRemoteMillisPrefersPrebuiltWhenPublished() {
        val prebuiltTs = 1765315200000L
        val newerUpstreamTs = 1765401600000L
        val olderUpstreamTs = 1765228800000L

        // Option 1: once prebuilt is published (> 0), ignore newer uncalibrated upstream commits
        assertEquals(
            prebuiltTs,
            DictionaryUpdateTracker.resolveEffectiveRemoteMillis(
                upstreamMillis = newerUpstreamTs,
                prebuiltMillis = prebuiltTs
            )
        )
        assertEquals(
            prebuiltTs,
            DictionaryUpdateTracker.resolveEffectiveRemoteMillis(
                upstreamMillis = olderUpstreamTs,
                prebuiltMillis = prebuiltTs
            )
        )

        // When prebuilt is unavailable / 404 / omitted from channel assets, fall back to upstream
        assertEquals(
            newerUpstreamTs,
            DictionaryUpdateTracker.resolveEffectiveRemoteMillis(
                upstreamMillis = newerUpstreamTs,
                prebuiltMillis = 0L
            )
        )
        assertEquals(
            0L,
            DictionaryUpdateTracker.resolveEffectiveRemoteMillis(
                upstreamMillis = 0L,
                prebuiltMillis = 0L
            )
        )
    }
}
