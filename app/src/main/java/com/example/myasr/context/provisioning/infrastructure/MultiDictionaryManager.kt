package com.example.myasr.context.provisioning.infrastructure

import com.example.myasr.AsrApp
import com.example.myasr.context.english.domain.EnglishCaseModel
import com.example.myasr.context.kanakanji.domain.JapaneseKanaUtils
import com.example.myasr.context.kanakanji.domain.KanaKanjiEngine
import com.example.myasr.context.kanakanji.domain.MozcPosCatalog
import com.example.myasr.context.kanakanji.infrastructure.MmapDictionaryCompiler
import com.example.myasr.context.provisioning.domain.DictionaryUpdateTracker

import android.content.Context
import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import java.io.BufferedReader
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.URL
import java.util.zip.GZIPInputStream

enum class DictionaryType(
    val id: String,
    val displayName: String,
    val description: String,
    val estimatedWords: String,
    val estimatedDownloadSize: String,
    val downloadUrls: List<String>,
    val isBz2: Boolean,
    val isCustomParser: Boolean = false
) {
    MOZC_GENERAL(
        id = "mozc_general",
        displayName = "Mozc 基本・一般語彙",
        description = "日常語・動詞・助詞・慣用句などの標準日本語語彙 (全10部)",
        estimatedWords = "約129万語",
        estimatedDownloadSize = "約12 MB",
        downloadUrls = (0..9).map {
            "https://raw.githubusercontent.com/google/mozc/master/src/data/dictionary_oss/dictionary%02d.txt".format(it)
        },
        isBz2 = false
    ),
    SUDACHIDICT(
        id = "sudachidict",
        displayName = "SudachiDict 現代語・複合語・新語",
        description = "WorksApplicationsによる最新現代日本語・IT用語・日常複合語辞書 (高頻度更新)",
        estimatedWords = "約128万語",
        estimatedDownloadSize = "約11.5 MB",
        downloadUrls = listOf(
            "https://raw.githubusercontent.com/utuhiro78/mozcdic-ut-sudachidict/master/mozcdic-ut-sudachidict.txt.bz2"
        ),
        isBz2 = true
    ),
    JAWIKI(
        id = "jawiki",
        displayName = "Wikipedia 百科事典",
        description = "Wikipedia記事名・組織・歴史・文化・概念などの網羅的固有名詞",
        estimatedWords = "約125万語",
        estimatedDownloadSize = "約12 MB",
        downloadUrls = listOf(
            "https://raw.githubusercontent.com/utuhiro78/mozcdic-ut-jawiki/master/mozcdic-ut-jawiki.txt.bz2"
        ),
        isBz2 = true
    ),
    PLACE_NAMES(
        id = "place_names",
        displayName = "地名・駅名・郵便番号",
        description = "日本郵便データ・全国市区町村・町名・鉄道駅・施設ランドマーク",
        estimatedWords = "約21万語",
        estimatedDownloadSize = "約1.7 MB",
        downloadUrls = listOf(
            "https://raw.githubusercontent.com/utuhiro78/mozcdic-ut-place-names/master/mozcdic-ut-place-names.txt.bz2"
        ),
        isBz2 = true
    ),
    PERSONAL_NAMES(
        id = "personal_names",
        displayName = "人名・姓名辞書",
        description = "日本の名字・名前・著名人の姓名データ",
        estimatedWords = "約8.7万語",
        estimatedDownloadSize = "約0.7 MB",
        downloadUrls = listOf(
            "https://raw.githubusercontent.com/utuhiro78/mozcdic-ut-personal-names/master/mozcdic-ut-personal-names.txt.bz2"
        ),
        isBz2 = true
    ),
    EMOJI_SYMBOLS(
        id = "emoji_symbols",
        displayName = "絵文字・記号・単漢字",
        description = "読みからUnicode絵文字、顔文字、特殊記号、異体字・難読単漢字",
        estimatedWords = "約1万語",
        estimatedDownloadSize = "約0.1 MB",
        downloadUrls = listOf(
            "https://raw.githubusercontent.com/google/mozc/master/src/data/emoji/emoji_data.tsv",
            "https://raw.githubusercontent.com/google/mozc/master/src/data/emoticon/emoticon.tsv",
            "https://raw.githubusercontent.com/google/mozc/master/src/data/single_kanji/single_kanji.tsv",
            "https://raw.githubusercontent.com/google/mozc/master/src/data/symbol/symbol.tsv"
        ),
        isBz2 = false,
        isCustomParser = true
    ),
    ENGLISH_LEXICON(
        id = "english_lexicon",
        displayName = "英語拡張・最新技術語彙辞書",
        description = "最新のOSSツール・開発フレームワーク・クラウド/SaaS名などの英語補完語彙 (月次更新)",
        estimatedWords = "約1.5万語",
        estimatedDownloadSize = "約2.5 MB (圧縮)",
        downloadUrls = listOf(
            "https://formulae.brew.sh/api/formula.json",
            "https://formulae.brew.sh/api/cask.json"
        ),
        isBz2 = false,
        isCustomParser = true
    );

    companion object {
        fun fromId(id: String): DictionaryType? = values().firstOrNull { it.id == id }
    }
}

class MultiDictionaryManager(private val context: Context) {

    private val TAG = "MultiDictManager"

    init {
        cleanupLegacyDatabase()
    }

    private fun cleanupLegacyDatabase() {
        try {
            val dbFile = context.getDatabasePath("mozc_dictionaries.db")
            if (dbFile.exists()) {
                val sizeMb = dbFile.length() / (1024 * 1024)
                context.deleteDatabase("mozc_dictionaries.db")
                Log.i(TAG, "Deleted legacy SQLite database ($sizeMb MB freed)")
            }
        } catch (e: Exception) {
            Log.w(TAG, "Legacy DB cleanup failed: ${e.message}")
        }
    }

    fun getEnglishOtaLexiconFile(): java.io.File {
        val dir = java.io.File(context.filesDir, "english")
        return java.io.File(dir, "english_case_lexicon_ota.tsv")
    }

    fun getDictFileForWrite(type: DictionaryType): java.io.File {
        if (type == DictionaryType.ENGLISH_LEXICON) {
            return getEnglishOtaLexiconFile()
        }
        val dir = KanaKanjiEngine.getInstance(context).getWritableMozcDir()
        return java.io.File(dir, "dict_${type.id}.bin")
    }

    fun getDictFile(type: DictionaryType): java.io.File {
        if (type == DictionaryType.ENGLISH_LEXICON) {
            return getEnglishOtaLexiconFile()
        }
        val engine = KanaKanjiEngine.getInstance(context)
        return KanaKanjiEngine.resolveBestFile(
            fileName = "dict_${type.id}.bin",
            searchDirs = engine.getMozcSearchDirs(),
            minLengthBytes = 65L
        ) ?: java.io.File(engine.getInternalMozcDir(), "dict_${type.id}.bin")
    }

    private fun readTokensCountFromHeader(file: java.io.File): Int {
        try {
            java.io.RandomAccessFile(file, "r").use { raf ->
                if (raf.length() >= 64) {
                    raf.seek(16)
                    val b0 = raf.read()
                    val b1 = raf.read()
                    val b2 = raf.read()
                    val b3 = raf.read()
                    if (b0 >= 0 && b1 >= 0 && b2 >= 0 && b3 >= 0) {
                        return (b0) or (b1 shl 8) or (b2 shl 16) or (b3 shl 24)
                    }
                }
            }
        } catch (_: Exception) {}
        return 0
    }

    fun getWordCount(type: DictionaryType): Int {
        if (type == DictionaryType.ENGLISH_LEXICON) {
            return EnglishOtaLexiconCompiler.countValidEntries(getEnglishOtaLexiconFile())
        }
        val file = getDictFile(type)
        if (!file.exists() || file.length() < 64) {
            if (type == DictionaryType.MOZC_GENERAL) {
                val engine = KanaKanjiEngine.getInstance(context)
                val legacy = KanaKanjiEngine.resolveBestFile(
                    fileName = "system_dictionary.bin",
                    searchDirs = engine.getMozcSearchDirs(),
                    minLengthBytes = 65L
                )
                if (legacy != null) {
                    return readTokensCountFromHeader(legacy)
                }
            }
            return 0
        }
        return readTokensCountFromHeader(file)
    }

    fun getTotalWordCount(): Int {
        return DictionaryType.values().sumOf { getWordCount(it) }
    }

    fun isDownloaded(type: DictionaryType): Boolean {
        return getWordCount(type) > 100
    }

    suspend fun deleteDictionary(type: DictionaryType) = withContext(Dispatchers.IO) {
        if (type == DictionaryType.ENGLISH_LEXICON) {
            val file = getEnglishOtaLexiconFile()
            if (file.exists()) runCatching { file.delete() }
            EnglishCaseModel.reloadWithOtaOverlay(null)
            syncEnglishSpellVocabIfInstalled()
            AsrApp.instanceOrNull?.dictionaryUpdateTracker?.clearLocalUpdatedAt(type.id)
            return@withContext
        }
        val engine = KanaKanjiEngine.getInstance(context)
        for (dir in engine.getMozcSearchDirs()) {
            val dictFile = java.io.File(dir, "dict_${type.id}.bin")
            if (dictFile.exists()) {
                runCatching { dictFile.delete() }
            }
            if (type == DictionaryType.MOZC_GENERAL) {
                val legacy = java.io.File(dir, "system_dictionary.bin")
                if (legacy.exists()) {
                    runCatching { legacy.delete() }
                }
            }
        }
        AsrApp.instanceOrNull?.dictionaryUpdateTracker?.clearLocalUpdatedAt(type.id)
        engine.reloadDictionaries()
    }

    private fun syncEnglishSpellVocabIfInstalled() {
        val spellDir = java.io.File(context.getExternalFilesDir(null), "english_spelling")
        if (spellDir.isDirectory) {
            EnglishCaseModel.exportVocabularyIfNeeded(java.io.File(spellDir, "vocab.txt"), force = true)
        }
        try {
            com.example.myasr.context.english.infrastructure.FutoSwipeEngine
                .getInstance(context)
                .reloadExtendedLexicon(forceExport = true)
        } catch (e: Exception) {
            Log.w(TAG, "Hot-reload extended swipe lexicon skipped: ${e.message}")
        }
    }

    private suspend fun downloadEnglishOtaLexicon(
        type: DictionaryType,
        onProgress: (percent: Int, statusText: String) -> Unit
    ): Result<Int> {
        onProgress(5, "${type.displayName} を準備中...")
        val accumulator = EnglishOtaLexiconCompiler.HomebrewAccumulator()
        val urlCount = type.downloadUrls.size

        type.downloadUrls.forEachIndexed { index, urlStr ->
            val sliceStart = 5 + (index.toDouble() / urlCount * 78).toInt()
            val sliceEnd = 5 + ((index + 1).toDouble() / urlCount * 78).toInt()
            onProgress(sliceStart, "${type.displayName} データ取得中 (${index + 1}/$urlCount)...")
            openStreamForUrl(
                urlStr = urlStr,
                isBz2 = false,
                onByteProgress = { bytesRead, contentLength ->
                    val pct = if (contentLength > 0L) {
                        sliceStart + ((bytesRead.toDouble() / contentLength.toDouble()) * (sliceEnd - sliceStart)).toInt()
                    } else {
                        sliceStart + 2
                    }
                    onProgress(
                        pct.coerceIn(sliceStart, sliceEnd.coerceAtLeast(sliceStart)),
                        "${type.displayName} 取得・解析中 (${index + 1}/$urlCount: ${bytesRead / 1024} KB)..."
                    )
                }
            ) { inputStream ->
                if (urlStr.contains("cask.json")) {
                    accumulator.ingestCaskStream(inputStream) { scanned ->
                        onProgress(
                            (sliceEnd - 2).coerceIn(sliceStart, 84),
                            "${type.displayName} 解析中... (${scanned}件)"
                        )
                    }
                } else {
                    accumulator.ingestFormulaStream(inputStream) { scanned ->
                        onProgress(
                            (sliceEnd - 2).coerceIn(sliceStart, 84),
                            "${type.displayName} 解析中... (${scanned}件)"
                        )
                    }
                }
            }
        }

        onProgress(88, "英語 OTA 語彙インデックスを構築中...")
        val targetFile = getEnglishOtaLexiconFile()
        val writtenCount = accumulator.writeToOtaTsvFile(targetFile)
        if (writtenCount <= 0) {
            return Result.failure(IllegalStateException("${type.displayName} の抽出語彙が0語でした"))
        }

        onProgress(95, "英語入力エンジンへホットリロード中...")
        val admitted = EnglishCaseModel.reloadWithOtaOverlay(targetFile)
        syncEnglishSpellVocabIfInstalled()
        AsrApp.instanceOrNull?.dictionaryUpdateTracker?.markDictionaryUpdated(type.id)

        onProgress(100, "完了 (${writtenCount}語 / 適用${admitted}語)")
        Log.i(TAG, "Completed ${type.displayName}: wrote $writtenCount entries, admitted $admitted OTA entries")
        return Result.success(writtenCount)
    }

    suspend fun downloadDictionary(
        type: DictionaryType,
        onProgress: (percent: Int, statusText: String) -> Unit
    ): Result<Int> = withContext(Dispatchers.IO) {
        try {
            if (type == DictionaryType.ENGLISH_LEXICON) {
                return@withContext downloadEnglishOtaLexicon(type, onProgress)
            }
            Log.i(TAG, "Starting download for ${type.displayName} (${type.id})")
            onProgress(5, "${type.displayName} を準備中...")

            val engine = KanaKanjiEngine.getInstance(context)
            val primaryTargetFile = getDictFileForWrite(type)

            var builder: MmapDictionaryCompiler.StreamingBuilder? = null
            var lastStreamError: IOException? = null
            for (streamAttempt in 0..1) {
                ensureActive()
                val currentBuilder = MmapDictionaryCompiler.StreamingBuilder(initialCapacity = 16384)
                var totalReadLines = 0
                val urlCount = type.downloadUrls.size
                try {
                    type.downloadUrls.forEachIndexed { index, urlStr ->
                        val sliceStart = 5 + (index.toDouble() / urlCount * 80).toInt()
                        val sliceEnd = 5 + ((index + 1).toDouble() / urlCount * 80).toInt()
                        var currentSlicePct = sliceStart
                        val retryTag = if (streamAttempt > 0) " (再試行)" else ""
                        onProgress(currentSlicePct, "${type.displayName} データ取得中 (${index + 1}/$urlCount)$retryTag...")

                        openStreamForUrl(
                            urlStr = urlStr,
                            isBz2 = type.isBz2,
                            onByteProgress = { bytesRead, contentLength ->
                                val pct = if (contentLength > 0L) {
                                    sliceStart + ((bytesRead.toDouble() / contentLength.toDouble()) * (sliceEnd - sliceStart)).toInt()
                                } else {
                                    (sliceStart + 2).coerceAtMost(sliceEnd)
                                }
                                currentSlicePct = maxOf(
                                    currentSlicePct,
                                    pct.coerceIn(sliceStart, sliceEnd.coerceAtLeast(sliceStart))
                                )
                                onProgress(
                                    currentSlicePct,
                                    "${type.displayName} 取得中 (${index + 1}/$urlCount: ${bytesRead / 1024} KB)..."
                                )
                            }
                        ) { inputStream ->
                            val reader = BufferedReader(InputStreamReader(inputStream, Charsets.UTF_8), 32768)
                            var line: String?

                            while (reader.readLine().also { line = it } != null) {
                                ensureActive()
                                val trimmed = line!!.trim()
                                if (trimmed.isEmpty() || trimmed.startsWith("#")) continue

                                totalReadLines++
                                if (type.isCustomParser) {
                                    parseCustomSpecialLine(urlStr, trimmed, currentBuilder)
                                } else {
                                    parseStandardMozcLine(trimmed, currentBuilder)
                                }

                                if (totalReadLines % 50000 == 0) {
                                    onProgress(
                                        currentSlicePct.coerceAtMost(85),
                                        "${type.displayName} 解析中... (${totalReadLines}行)"
                                    )
                                }
                            }
                        }
                    }
                    builder = currentBuilder
                    lastStreamError = null
                    break
                } catch (e: CancellationException) {
                    throw e
                } catch (ioe: IOException) {
                    lastStreamError = ioe
                    Log.w(TAG, "Stream error for ${type.displayName} (attempt ${streamAttempt + 1}/2): ${ioe.message}")
                    if (streamAttempt == 0) {
                        delay(1500L)
                    }
                }
            }

            if (builder == null) {
                throw lastStreamError ?: IllegalStateException("${type.displayName} の取得に失敗しました")
            }

            ensureActive()
            if (builder.tokenCount <= 0) {
                return@withContext Result.failure(IllegalStateException("${type.displayName} のデータが空でした"))
            }

            onProgress(88, "バイナリ辞書をコンパイル中 (MYASRDIC v1)...")
            var effectiveTargetFile = primaryTargetFile
            var compileResult = builder.compileToFile(
                primaryTargetFile,
                isCancelled = { !isActive }
            )

            if (compileResult.isFailure) {
                val failure = compileResult.exceptionOrNull()
                if (failure is CancellationException) {
                    return@withContext compileResult
                }
                val internalDir = engine.getInternalMozcDir()
                val fallbackFile = java.io.File(internalDir, primaryTargetFile.name)
                if (primaryTargetFile.parentFile != internalDir) {
                    Log.w(
                        TAG,
                        "Compile failed at ${primaryTargetFile.absolutePath} (${failure?.message}); retrying fallback at ${fallbackFile.absolutePath}"
                    )
                    effectiveTargetFile = fallbackFile
                    compileResult = builder.compileToFile(
                        fallbackFile,
                        isCancelled = { !isActive }
                    )
                }
            }

            if (compileResult.isFailure) {
                return@withContext compileResult
            }
            val totalTokens = compileResult.getOrDefault(0)
            if (totalTokens <= 0) {
                return@withContext Result.failure(IllegalStateException("${type.displayName} のコンパイル結果が0語でした"))
            }

            // Clean up any older duplicate binary in secondary mozc directories so newest file is unambiguous
            val effectiveCanonical = runCatching { effectiveTargetFile.canonicalPath }.getOrElse { effectiveTargetFile.absolutePath }
            for (dir in engine.getMozcSearchDirs()) {
                val otherFile = java.io.File(dir, effectiveTargetFile.name)
                val otherCanonical = runCatching { otherFile.canonicalPath }.getOrElse { otherFile.absolutePath }
                if (otherCanonical != effectiveCanonical && otherFile.exists()) {
                    runCatching { otherFile.delete() }
                }
            }

            onProgress(96, "変換エンジンへ反映中...")
            engine.reloadDictionaries()
            val tracker = AsrApp.instanceOrNull?.dictionaryUpdateTracker
            tracker?.markDictionaryUpdated(type.id)
            if (type == DictionaryType.MOZC_GENERAL) {
                tracker?.markDictionaryUpdated(DictionaryUpdateTracker.BASE_DICT_ID)
            }

            onProgress(100, "完了 (${totalTokens}語)")
            Log.i(TAG, "Completed ${type.displayName}: $totalTokens tokens compiled to ${effectiveTargetFile.absolutePath}")
            Result.success(totalTokens)
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            Log.e(TAG, "Failed downloading ${type.displayName}: ${t.message}", t)
            val ex = if (t is Exception) t else RuntimeException(t.message ?: t.javaClass.simpleName, t)
            Result.failure(ex)
        }
    }

    suspend fun downloadAllDictionaries(
        onProgress: (percent: Int, statusText: String) -> Unit
    ): Result<Int> = downloadAllDictionaries(onDictProgress = null, onProgress = onProgress)

    suspend fun downloadAllDictionaries(
        onDictProgress: ((dictId: String, dictPercent: Int, dictStatus: String, pendingIds: Set<String>, completedCount: Int) -> Unit)? = null,
        onProgress: (percent: Int, statusText: String) -> Unit
    ): Result<Int> = withContext(Dispatchers.IO) {
        try {
            val allTypes = DictionaryType.values()
            var grandTotal = 0
            val failedDicts = mutableListOf<String>()
            var firstError: String? = null
            val pendingIds = allTypes.map { it.id }.toMutableSet()
            var completedCount = 0

            allTypes.forEachIndexed { idx, type ->
                pendingIds.remove(type.id)
                val pendingSnapshot = pendingIds.toSet()
                val stepBase = (idx.toDouble() / allTypes.size * 100).toInt()
                val stepRange = (1.0 / allTypes.size * 100).toInt()

                onDictProgress?.invoke(type.id, 0, "${type.displayName} を準備中...", pendingSnapshot, completedCount)
                onProgress(stepBase, "ダウンロード中 (${idx + 1}/${allTypes.size}): ${type.displayName}")

                val result = downloadDictionary(type) { pct, msg ->
                    val overallPct = stepBase + ((pct.toDouble() / 100) * stepRange).toInt()
                    onDictProgress?.invoke(type.id, pct, msg, pendingSnapshot, completedCount)
                    onProgress(overallPct.coerceIn(0, 99), msg)
                }

                completedCount++
                if (result.isSuccess) {
                    grandTotal += result.getOrDefault(0)
                } else {
                    failedDicts.add(type.displayName)
                    val errMsg = result.exceptionOrNull()?.message
                    if (firstError == null && !errMsg.isNullOrBlank()) {
                        firstError = errMsg
                    }
                    Log.w(TAG, "Partial failure on ${type.displayName}: $errMsg")
                }
                onDictProgress?.invoke(type.id, 100, "", pendingSnapshot, completedCount)
            }

            KanaKanjiEngine.getInstance(context).reloadDictionaries()
            if (failedDicts.isNotEmpty()) {
                val reasonSuffix = firstError?.let { ": $it" } ?: ""
                val msg = "一部の辞書の導入に失敗しました (${failedDicts.joinToString("・")})$reasonSuffix"
                onProgress(100, msg)
                Result.failure(IllegalStateException(msg))
            } else {
                onProgress(100, "全辞書のインストールが完了しました (計 ${grandTotal}語)")
                Result.success(grandTotal)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            Log.e(TAG, "Download all failed: ${t.message}", t)
            val ex = if (t is Exception) t else RuntimeException(t.message ?: t.javaClass.simpleName, t)
            Result.failure(ex)
        }
    }

    private class CountingInputStream(
        input: InputStream,
        private val contentLength: Long,
        private val onByteProgress: ((bytesRead: Long, contentLength: Long) -> Unit)?
    ) : FilterInputStream(input) {
        private var bytesRead = 0L
        private var lastNotifiedBytes = 0L
        private var lastNotifiedMs = 0L

        override fun read(): Int {
            val b = super.read()
            if (b >= 0) {
                bytesRead++
                maybeNotify()
            }
            return b
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            val n = super.read(b, off, len)
            if (n > 0) {
                bytesRead += n
                maybeNotify()
            }
            return n
        }

        private fun maybeNotify() {
            val cb = onByteProgress ?: return
            val now = System.currentTimeMillis()
            if (bytesRead - lastNotifiedBytes >= 65536L || now - lastNotifiedMs >= 150L ||
                (contentLength > 0L && bytesRead >= contentLength)
            ) {
                lastNotifiedBytes = bytesRead
                lastNotifiedMs = now
                cb(bytesRead, contentLength)
            }
        }
    }

    private suspend fun openStreamForUrl(
        urlStr: String,
        isBz2: Boolean,
        onByteProgress: ((bytesRead: Long, contentLength: Long) -> Unit)? = null,
        block: (InputStream) -> Unit
    ) {
        var lastError: Exception? = null
        for (attempt in 0..2) {
            currentCoroutineContext().ensureActive()
            var conn: HttpURLConnection? = null
            try {
                var currentUrl = urlStr
                var redirectCount = 0
                while (redirectCount < 5) {
                    val url = URL(currentUrl)
                    val candidate = url.openConnection() as HttpURLConnection
                    candidate.instanceFollowRedirects = false
                    candidate.connectTimeout = 20000
                    candidate.readTimeout = 60000
                    candidate.setRequestProperty("User-Agent", "JotInput-Android/1.0")
                    val code = candidate.responseCode
                    if (code == HttpURLConnection.HTTP_MOVED_PERM ||
                        code == HttpURLConnection.HTTP_MOVED_TEMP ||
                        code == 303 ||
                        code == 307 ||
                        code == 308
                    ) {
                        val location = candidate.getHeaderField("Location")
                        candidate.disconnect()
                        if (!location.isNullOrBlank()) {
                            currentUrl = URL(URL(currentUrl), location).toString()
                            redirectCount++
                            continue
                        }
                    }
                    conn = candidate
                    break
                }

                val activeConn = conn ?: throw IOException("Too many redirects for $urlStr")
                val responseCode = activeConn.responseCode
                if (responseCode != HttpURLConnection.HTTP_OK) {
                    val msg = "HTTP $responseCode: ${activeConn.responseMessage} for $urlStr"
                    activeConn.disconnect()
                    val retryable = responseCode == 429 || responseCode >= 500
                    if (retryable && attempt < 2) {
                        lastError = IOException(msg)
                        delay((attempt + 1) * 1000L)
                        continue
                    }
                    throw IllegalStateException(msg)
                }

                val contentLength = activeConn.contentLengthLong
                val rawStream = CountingInputStream(activeConn.inputStream, contentLength, onByteProgress)
                val inputStream: InputStream = if (isBz2) {
                    BZip2InputStream(rawStream, decompressConcatenated = true)
                } else if (activeConn.contentEncoding?.equals("gzip", ignoreCase = true) == true) {
                    GZIPInputStream(rawStream)
                } else {
                    rawStream
                }

                inputStream.use { stream ->
                    block(stream)
                }
                return
            } catch (e: CancellationException) {
                throw e
            } catch (e: IOException) {
                lastError = e
                if (attempt < 2) {
                    Log.w(TAG, "Retrying HTTP stream ($urlStr) after attempt ${attempt + 1}/3: ${e.message}")
                    delay((attempt + 1) * 1000L)
                } else {
                    throw e
                }
            } finally {
                runCatching { conn?.disconnect() }
            }
        }
        throw lastError ?: IOException("Failed opening $urlStr")
    }

    private fun parseStandardMozcLine(
        trimmed: String,
        builder: MmapDictionaryCompiler.StreamingBuilder
    ) {
        val parts = trimmed.split("\t")
        if (parts.size >= 5) {
            // reading, left_id, right_id, cost, surface
            val reading = JapaneseKanaUtils.normalizeReading(parts[0])
            val lid = parts[1].toIntOrNull()?.takeIf { it > 0 } ?: MozcPosCatalog.POS_NOUN_GENERAL
            val rid = parts[2].toIntOrNull()?.takeIf { it > 0 } ?: MozcPosCatalog.POS_NOUN_GENERAL
            val cost = parts[3].toIntOrNull() ?: 8000
            val surface = parts[4]
            if (reading.isNotBlank() && surface.isNotBlank()) {
                builder.addToken(reading, surface, cost, lid, rid)
            }
        } else if (parts.size >= 2) {
            val reading = JapaneseKanaUtils.normalizeReading(parts[0])
            val surface = parts[1]
            val cost = if (parts.size >= 3) parts[2].toIntOrNull() ?: 6000 else 6000
            if (reading.isNotBlank() && surface.isNotBlank()) {
                builder.addToken(reading, surface, cost, MozcPosCatalog.POS_NOUN_GENERAL, MozcPosCatalog.POS_NOUN_GENERAL)
            }
        }
    }

    private fun parseCustomSpecialLine(
        urlStr: String,
        trimmed: String,
        builder: MmapDictionaryCompiler.StreamingBuilder
    ) {
        when {
            urlStr.contains("emoji_data.tsv") -> {
                val parts = trimmed.split("\t")
                if (parts.size >= 3) {
                    val emoji = parts[1]
                    val readings = parts[2].split(" ")
                    for (r in readings) {
                        val norm = JapaneseKanaUtils.normalizeReading(r)
                        if (norm.isNotBlank() && emoji.isNotBlank()) {
                            builder.addToken(norm, emoji, 5500, MozcPosCatalog.POS_SYMBOL, MozcPosCatalog.POS_SYMBOL)
                        }
                    }
                }
            }
            urlStr.contains("emoticon.tsv") -> {
                val parts = trimmed.split("\t")
                if (parts.size >= 2) {
                    val emoticon = parts[0]
                    val readings = parts[1].split(" ")
                    for (r in readings) {
                        val norm = JapaneseKanaUtils.normalizeReading(r)
                        if (norm.isNotBlank() && emoticon.isNotBlank()) {
                            builder.addToken(norm, emoticon, 4500, MozcPosCatalog.POS_SYMBOL, MozcPosCatalog.POS_SYMBOL)
                        }
                    }
                }
            }
            urlStr.contains("single_kanji.tsv") -> {
                val parts = trimmed.split("\t")
                if (parts.size >= 2) {
                    val reading = JapaneseKanaUtils.normalizeReading(parts[0])
                    val kanjiString = parts[1]
                    if (reading.isNotBlank()) {
                        kanjiString.forEachIndexed { idx, ch ->
                            val kanjiCost = (7500 + idx * 120).coerceAtMost(14000)
                            builder.addToken(reading, ch.toString(), kanjiCost, MozcPosCatalog.POS_NOUN_GENERAL, MozcPosCatalog.POS_NOUN_GENERAL)
                        }
                    }
                }
            }
            urlStr.contains("symbol.tsv") -> {
                val parts = trimmed.split("\t")
                if (parts.size >= 2) {
                    val reading = JapaneseKanaUtils.normalizeReading(parts[0])
                    val symbol = parts[1]
                    if (reading.isNotBlank() && symbol.isNotBlank()) {
                        builder.addToken(reading, symbol, 4000, MozcPosCatalog.POS_SYMBOL, MozcPosCatalog.POS_SYMBOL)
                    }
                }
            }
        }
    }
}
