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
import java.io.ByteArrayInputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest

class MultiDictionaryTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun testDictionaryTypesConfigured() {
        val types = DictionaryType.values()
        assertEquals(7, types.size)

        val mozcGeneral = DictionaryType.MOZC_GENERAL
        assertEquals(
            "https://github.com/kenichikurihara/jotinput/releases/download/lexicon-jp-latest/dict_mozc_general.bin.gz",
            mozcGeneral.prebuiltBinaryUrl
        )
        assertEquals("mozc_general", mozcGeneral.metadataAssetKey)

        val sudachidict = DictionaryType.SUDACHIDICT
        assertEquals(
            "https://github.com/kenichikurihara/jotinput/releases/download/lexicon-jp-latest/dict_sudachidict.bin.gz",
            sudachidict.prebuiltBinaryUrl
        )
        assertEquals("sudachidict", sudachidict.metadataAssetKey)

        val jawiki = DictionaryType.JAWIKI
        assertEquals(
            "https://github.com/kenichikurihara/jotinput/releases/download/lexicon-jawiki-latest/dict_jawiki.bin.gz",
            jawiki.prebuiltBinaryUrl
        )
        assertEquals("jawiki", jawiki.metadataAssetKey)

        val places = DictionaryType.PLACE_NAMES
        assertEquals(
            "https://github.com/kenichikurihara/jotinput/releases/download/lexicon-jp-latest/dict_place_names.bin.gz",
            places.prebuiltBinaryUrl
        )
        assertEquals("place_names", places.metadataAssetKey)

        val names = DictionaryType.PERSONAL_NAMES
        assertEquals(
            "https://github.com/kenichikurihara/jotinput/releases/download/lexicon-jp-latest/dict_personal_names.bin.gz",
            names.prebuiltBinaryUrl
        )
        assertEquals("personal_names", names.metadataAssetKey)

        val emoji = DictionaryType.EMOJI_SYMBOLS
        assertEquals(
            "https://github.com/kenichikurihara/jotinput/releases/download/lexicon-jp-latest/dict_emoji_symbols.bin.gz",
            emoji.prebuiltBinaryUrl
        )
        assertEquals("emoji_symbols", emoji.metadataAssetKey)

        val englishLexicon = DictionaryType.ENGLISH_LEXICON
        assertEquals(
            "https://github.com/kenichikurihara/jotinput/releases/download/lexicon-latest/english_case_lexicon.tsv.gz",
            englishLexicon.prebuiltBinaryUrl
        )
        assertEquals("caseLexiconGz", englishLexicon.metadataAssetKey)

        // All 7 dictionaries must use HTTPS GitHub Releases prebuilt assets strictly (fail-closed, no raw upstream)
        for (dict in types) {
            assertTrue(
                "Prebuilt URL for ${dict.id} must be HTTPS GitHub Releases: ${dict.prebuiltBinaryUrl}",
                dict.prebuiltBinaryUrl.startsWith("https://github.com/kenichikurihara/jotinput/releases/download/")
            )
            assertTrue(dict.prebuiltBinaryUrl.endsWith(".gz"))
        }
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

    @Test
    fun testInstallPrebuiltBinaryStreamValidatesHeaderSha256AndPreservesExistingOnFailure() {
        val dir = tempFolder.newFolder("prebuilt_install")
        val sourceFile = File(dir, "source.bin")
        val builder = MmapDictionaryCompiler.StreamingBuilder(initialCapacity = 4)
        builder.addToken("てすと", "テスト", 3800, 1851, 1851)
        assertTrue(builder.compileToFile(sourceFile).isSuccess)

        val validBytes = sourceFile.readBytes()
        val expectedSha256 = MessageDigest.getInstance("SHA-256")
            .digest(validBytes)
            .joinToString("") { b -> "%02x".format(b.toInt() and 0xFF) }

        val targetFile = File(dir, "dict_sudachidict.bin")
        val okRes = MmapDictionaryCompiler.installPrebuiltBinaryStream(
            binaryStream = ByteArrayInputStream(validBytes),
            targetFile = targetFile,
            expectedSha256 = expectedSha256
        )
        assertTrue("Expected prebuilt install to succeed: ${okRes.exceptionOrNull()}", okRes.isSuccess)
        assertEquals(1, okRes.getOrNull())
        MmapDictionary.loadFromFile(targetFile)!!.use { dict ->
            assertEquals("テスト", dict.getExactTokens("てすと")?.firstOrNull()?.surface)
        }

        // Wrong SHA-256 must fail AND preserve existing valid targetFile
        val badShaRes = MmapDictionaryCompiler.installPrebuiltBinaryStream(
            binaryStream = ByteArrayInputStream(validBytes),
            targetFile = targetFile,
            expectedSha256 = "0".repeat(64)
        )
        assertTrue(badShaRes.isFailure)
        assertTrue(targetFile.readBytes().contentEquals(validBytes))

        // Invalid magic header must fail AND preserve existing valid targetFile
        val badMagic = ByteArray(128)
        val badMagicRes = MmapDictionaryCompiler.installPrebuiltBinaryStream(
            binaryStream = ByteArrayInputStream(badMagic),
            targetFile = targetFile
        )
        assertTrue(badMagicRes.isFailure)
        assertTrue(targetFile.readBytes().contentEquals(validBytes))

        // Crafted out-of-bounds header must fail AND preserve existing valid targetFile
        val crafted = ByteBuffer.allocate(64).order(ByteOrder.LITTLE_ENDIAN).apply {
            putInt(0, MmapDictionary.MAGIC_1)
            putInt(4, MmapDictionary.MAGIC_2)
            putShort(8, MmapDictionary.VERSION.toShort())
            putInt(12, 99999)
            putInt(16, 1)
            putInt(20, 64)
            putInt(24, 64)
            putInt(28, 64)
            putInt(32, 0)
        }.array()
        val craftedRes = MmapDictionaryCompiler.installPrebuiltBinaryStream(
            binaryStream = ByteArrayInputStream(crafted),
            targetFile = targetFile
        )
        assertTrue(craftedRes.isFailure)
        assertTrue(targetFile.readBytes().contentEquals(validBytes))
        assertFalse(File(dir, "${targetFile.name}.tmp").exists())
    }
}
