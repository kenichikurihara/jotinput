package com.example.myasr

import com.example.myasr.context.kanakanji.domain.KanaKanjiEngine
import com.example.myasr.context.kanakanji.domain.MmapDictionary
import com.example.myasr.context.kanakanji.infrastructure.MmapDictionaryCompiler
import com.example.myasr.context.provisioning.infrastructure.DictionaryType

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class MultiDictionaryTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun testDictionaryTypesConfigured() {
        val types = DictionaryType.values()
        assertEquals(7, types.size)

        val mozcGeneral = DictionaryType.MOZC_GENERAL
        assertEquals(10, mozcGeneral.downloadUrls.size)
        assertTrue(mozcGeneral.downloadUrls[0].endsWith("dictionary00.txt"))
        assertTrue(mozcGeneral.downloadUrls[9].endsWith("dictionary09.txt"))

        val sudachidict = DictionaryType.SUDACHIDICT
        assertTrue(sudachidict.isBz2)
        assertEquals(1, sudachidict.downloadUrls.size)
        assertTrue(sudachidict.downloadUrls[0].contains("mozcdic-ut-sudachidict"))

        val jawiki = DictionaryType.JAWIKI
        assertTrue(jawiki.isBz2)

        val places = DictionaryType.PLACE_NAMES
        assertTrue(places.isBz2)

        val names = DictionaryType.PERSONAL_NAMES
        assertTrue(names.isBz2)

        val emoji = DictionaryType.EMOJI_SYMBOLS
        assertTrue(emoji.isCustomParser)
        assertEquals(4, emoji.downloadUrls.size)

        val englishLexicon = DictionaryType.ENGLISH_LEXICON
        assertTrue(englishLexicon.isCustomParser)
        assertEquals(2, englishLexicon.downloadUrls.size)
    }

    @Test
    fun testDictionaryTypeFromId() {
        assertNotNull(DictionaryType.fromId("mozc_general"))
        assertNotNull(DictionaryType.fromId("sudachidict"))
        assertNotNull(DictionaryType.fromId("jawiki"))
        assertNotNull(DictionaryType.fromId("place_names"))
        assertNotNull(DictionaryType.fromId("personal_names"))
        assertNotNull(DictionaryType.fromId("emoji_symbols"))
        assertNotNull(DictionaryType.fromId("english_lexicon"))
    }

    @Test
    fun testResolveWritableDirFallsBackWhenExternalIsUnwritable() {
        val internalDir = File(tempFolder.root, "internal/mozc")
        val extWritableDir = tempFolder.newFolder("ext_writable")
        assertTrue(KanaKanjiEngine.isDirectoryWritable(extWritableDir))
        assertEquals(extWritableDir, KanaKanjiEngine.resolveWritableDir(extWritableDir, internalDir))

        // Null external dir falls back cleanly and creates internalDir
        assertEquals(internalDir, KanaKanjiEngine.resolveWritableDir(null, internalDir))
        assertTrue(internalDir.isDirectory)

        // Regular file blocking external dir path cannot be created as a directory -> fallback
        val blockingFile = tempFolder.newFile("blocking_file")
        assertFalse(KanaKanjiEngine.isDirectoryWritable(blockingFile))
        assertEquals(internalDir, KanaKanjiEngine.resolveWritableDir(blockingFile, internalDir))

        // Unwritable external directory (e.g., ARCVM shell:ext_data_rw 2775) -> fallback
        val readOnlyExtDir = tempFolder.newFolder("ext_readonly")
        try {
            if (readOnlyExtDir.setWritable(false) && !KanaKanjiEngine.isDirectoryWritable(readOnlyExtDir)) {
                assertEquals(internalDir, KanaKanjiEngine.resolveWritableDir(readOnlyExtDir, internalDir))
            }
        } finally {
            readOnlyExtDir.setWritable(true)
        }
    }

    @Test
    fun testResolveBestFilePicksNewestValidBinaryAcrossDirectories() {
        val internalDir = tempFolder.newFolder("int_mozc")
        val extDir = tempFolder.newFolder("ext_mozc")

        assertNull(KanaKanjiEngine.resolveBestFile("dict_jawiki.bin", listOf(internalDir, extDir), minLengthBytes = 65L))

        val tooSmall = File(internalDir, "dict_jawiki.bin").apply { writeBytes(ByteArray(32)) }
        assertTrue(tooSmall.exists())
        assertNull(KanaKanjiEngine.resolveBestFile("dict_jawiki.bin", listOf(internalDir, extDir), minLengthBytes = 65L))

        val extValid = File(extDir, "dict_jawiki.bin").apply {
            writeBytes(ByteArray(128))
            setLastModified(1_700_000_000_000L)
        }
        assertEquals(extValid, KanaKanjiEngine.resolveBestFile("dict_jawiki.bin", listOf(internalDir, extDir), minLengthBytes = 65L))

        val intNewer = File(internalDir, "dict_jawiki.bin").apply {
            writeBytes(ByteArray(128))
            setLastModified(1_800_000_000_000L)
        }
        assertEquals(intNewer, KanaKanjiEngine.resolveBestFile("dict_jawiki.bin", listOf(internalDir, extDir), minLengthBytes = 65L))

        // Equal timestamp prefers first directory (internalDir)
        extValid.setLastModified(1_800_000_000_000L)
        assertEquals(intNewer, KanaKanjiEngine.resolveBestFile("dict_jawiki.bin", listOf(internalDir, extDir), minLengthBytes = 65L))
    }

    @Test
    fun testStreamingBuilderFallbackCompilesAfterPrimaryDirFailure() {
        val blockingFile = tempFolder.newFile("unwritable_parent")
        val unreachablePrimary = File(blockingFile, "dict_personal_names.bin")
        val fallbackDir = tempFolder.newFolder("fallback_internal_mozc")
        val fallbackTarget = File(fallbackDir, "dict_personal_names.bin")

        val builder = MmapDictionaryCompiler.StreamingBuilder(initialCapacity = 8)
        builder.addToken("すずき", "鈴木", 4000, 1851, 1851)
        builder.addToken("たなか", "田中", 4100, 1851, 1851)

        val primaryResult = builder.compileToFile(unreachablePrimary)
        assertTrue("Expected failure on unwritable primary dir", primaryResult.isFailure)

        // Same builder instance must compile cleanly onto writable fallback target without re-downloading
        val fallbackResult = builder.compileToFile(fallbackTarget)
        assertTrue("Expected fallback compile success: ${fallbackResult.exceptionOrNull()}", fallbackResult.isSuccess)
        assertEquals(2, fallbackResult.getOrNull())
        assertTrue(fallbackTarget.isFile && fallbackTarget.length() > 64L)

        val mmap = MmapDictionary.loadFromFile(fallbackTarget)
        assertNotNull(mmap)
        mmap!!.use { dict ->
            assertEquals(2, dict.numTokens)
            assertEquals("鈴木", dict.getExactTokens("すずき")?.firstOrNull()?.surface)
            assertEquals("田中", dict.getExactTokens("たなか")?.firstOrNull()?.surface)
        }
    }
}
