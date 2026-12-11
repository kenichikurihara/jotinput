package com.example.myasr.context.provisioning.infrastructure

import com.example.myasr.AsrApp
import com.example.myasr.context.english.domain.EnglishCaseModel
import com.example.myasr.context.kanakanji.domain.KanaKanjiEngine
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
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.util.zip.GZIPInputStream

enum class DictionaryType(
    val id: String,
    val displayName: String,
    val description: String,
    val estimatedWords: String,
    val estimatedDownloadSize: String,
    val prebuiltBinaryUrl: String,
    val metadataAssetKey: String = id
) {
    MOZC_GENERAL(
        id = "mozc_general",
        displayName = "Mozc 基本・一般語彙",
        description = "日常語・動詞・助詞・慣用句などの標準日本語語彙 (全10部)",
        estimatedWords = "約122万語",
        estimatedDownloadSize = "約18 MB",
        prebuiltBinaryUrl = "https://github.com/kenichikurihara/jotinput/releases/download/lexicon-jp-latest/dict_mozc_general.bin.gz"
    ),
    SUDACHIDICT(
        id = "sudachidict",
        displayName = "SudachiDict 現代語・複合語・新語",
        description = "WorksApplicationsによる最新現代日本語・IT用語・日常複合語辞書 (高頻度更新)",
        estimatedWords = "約127万語",
        estimatedDownloadSize = "約25 MB",
        prebuiltBinaryUrl = "https://github.com/kenichikurihara/jotinput/releases/download/lexicon-jp-latest/dict_sudachidict.bin.gz"
    ),
    JAWIKI(
        id = "jawiki",
        displayName = "Wikipedia 百科事典",
        description = "Wikipedia記事名・組織・歴史・文化・概念などの網羅的固有名詞",
        estimatedWords = "約126万語",
        estimatedDownloadSize = "約27 MB",
        prebuiltBinaryUrl = "https://github.com/kenichikurihara/jotinput/releases/download/lexicon-jawiki-latest/dict_jawiki.bin.gz"
    ),
    PLACE_NAMES(
        id = "place_names",
        displayName = "地名・駅名・郵便番号",
        description = "日本郵便データ・全国市区町村・町名・鉄道駅・施設ランドマーク",
        estimatedWords = "約21万語",
        estimatedDownloadSize = "約4.2 MB",
        prebuiltBinaryUrl = "https://github.com/kenichikurihara/jotinput/releases/download/lexicon-jp-latest/dict_place_names.bin.gz"
    ),
    PERSONAL_NAMES(
        id = "personal_names",
        displayName = "人名・姓名辞書",
        description = "日本の名字・名前・著名人の姓名データ",
        estimatedWords = "約8.8万語",
        estimatedDownloadSize = "約1.7 MB",
        prebuiltBinaryUrl = "https://github.com/kenichikurihara/jotinput/releases/download/lexicon-jp-latest/dict_personal_names.bin.gz"
    ),
    EMOJI_SYMBOLS(
        id = "emoji_symbols",
        displayName = "絵文字・記号・単漢字",
        description = "読みからUnicode絵文字、顔文字、特殊記号、異体字・難読単漢字",
        estimatedWords = "約3.6万語",
        estimatedDownloadSize = "約0.3 MB",
        prebuiltBinaryUrl = "https://github.com/kenichikurihara/jotinput/releases/download/lexicon-jp-latest/dict_emoji_symbols.bin.gz"
    ),
    ENGLISH_LEXICON(
        id = "english_lexicon",
        displayName = "英語拡張・最新技術語彙辞書",
        description = "最新のOSSツール・開発フレームワーク・クラウド/SaaS名などの事前ビルド英語補完語彙 (月次更新)",
        estimatedWords = "約3.3万語",
        estimatedDownloadSize = "約0.4 MB",
        prebuiltBinaryUrl = "https://github.com/kenichikurihara/jotinput/releases/download/lexicon-latest/english_case_lexicon.tsv.gz",
        metadataAssetKey = "caseLexiconGz"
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

    private suspend fun <T> executePrebuiltDownloadWithRetries(
        urlStr: String,
        actionLabel: String,
        isGzippedByDefault: Boolean = urlStr.endsWith(".gz", ignoreCase = true),
        consumer: (conn: HttpURLConnection, payloadStream: InputStream) -> Result<T>
    ): Result<T> {
        var lastError: Exception? = null
        for (attempt in 0..2) {
            currentCoroutineContext().ensureActive()
            var conn: HttpURLConnection? = null
            try {
                val ctx = currentCoroutineContext()
                val resolved = HttpsDownloadGuard.openHttpsConnection(
                    initialUrl = urlStr,
                    connectTimeoutMs = 15_000,
                    readTimeoutMs = 60_000,
                    maxRedirects = 5,
                    checkActive = { ctx.ensureActive() }
                )
                val activeConn = resolved.connection
                conn = activeConn
                val responseCode = resolved.responseCode
                if (responseCode != HttpURLConnection.HTTP_OK) {
                    val msg = "$actionLabel: HTTP $responseCode ${activeConn.responseMessage ?: ""}".trim()
                    activeConn.disconnect()
                    val retryable = responseCode == 429 || responseCode >= 500
                    if (retryable && attempt < 2) {
                        lastError = IOException(msg)
                        delay((attempt + 1) * 1000L)
                        continue
                    }
                    return Result.failure(IllegalStateException(msg))
                }

                val rawStream = activeConn.inputStream
                val isGzipped = isGzippedByDefault ||
                    activeConn.contentEncoding?.equals("gzip", ignoreCase = true) == true
                val payloadStream: InputStream = if (isGzipped) GZIPInputStream(rawStream) else rawStream
                return consumer(activeConn, payloadStream)
            } catch (e: CancellationException) {
                throw e
            } catch (e: IOException) {
                lastError = e
                if (attempt < 2) {
                    Log.w(TAG, "Retrying prebuilt download ($urlStr) attempt ${attempt + 1}/3: ${e.message}")
                    delay((attempt + 1) * 1000L)
                }
            } catch (t: Throwable) {
                Log.e(TAG, "$actionLabel failed: ${t.message}", t)
                val ex = if (t is Exception) t else RuntimeException(t.message ?: t.javaClass.simpleName, t)
                return Result.failure(ex)
            } finally {
                runCatching { conn?.disconnect() }
            }
        }
        return Result.failure(lastError ?: IOException("$actionLabel に失敗しました"))
    }

    private suspend fun downloadPrebuiltEnglishLexicon(
        type: DictionaryType,
        onProgress: (percent: Int, statusText: String) -> Unit
    ): Result<Int> {
        val prebuiltUrl = type.prebuiltBinaryUrl
        onProgress(5, "${type.displayName} を取得中...")
        val ctx = currentCoroutineContext()
        val targetFile = getEnglishOtaLexiconFile()

        val installRes = executePrebuiltDownloadWithRetries(
            urlStr = prebuiltUrl,
            actionLabel = type.displayName
        ) { activeConn, payloadStream ->
            ctx.ensureActive()
            val contentLength = activeConn.contentLengthLong
            // payloadStream already wrapped in GZIPInputStream when .gz; wrap BoundedInputStream directly
            val progressWrapper = CountingInputStream(payloadStream, contentLength) { bytesRead, _ ->
                onProgress(
                    50,
                    "${type.displayName} ビルド済み辞書を受信中 (${bytesRead / 1024} KB展開済)..."
                )
            }
            val bounded = HttpsDownloadGuard.BoundedInputStream(
                progressWrapper,
                64L * 1024L * 1024L,
                prebuiltUrl
            )
            onProgress(15, "${type.displayName} ビルド済み語彙をインストール中...")
            val count = bounded.use { stream ->
                EnglishOtaLexiconCompiler.installPrebuiltTsvStream(
                    tsvStream = stream,
                    outputFile = targetFile,
                    maxEntries = EnglishOtaLexiconCompiler.MAX_PREBUILT_LEXICON_ENTRIES
                )
            }
            if (count <= 0) {
                Result.failure(IllegalStateException("${type.displayName} のビルド済みデータが空でした"))
            } else {
                Result.success(count)
            }
        }

        if (installRes.isFailure) {
            return installRes
        }
        val writtenCount = installRes.getOrDefault(0)
        onProgress(95, "英語入力エンジンへホットリロード中...")
        val admitted = EnglishCaseModel.reloadWithOtaOverlay(targetFile)
        syncEnglishSpellVocabIfInstalled()
        AsrApp.instanceOrNull?.dictionaryUpdateTracker?.markDictionaryUpdated(type.id)

        onProgress(100, "完了 (${writtenCount}語 / 適用${admitted}語)")
        Log.i(TAG, "Completed prebuilt ${type.displayName}: wrote $writtenCount entries, admitted $admitted entries")
        return Result.success(writtenCount)
    }

    private suspend fun downloadPrebuiltBinary(
        type: DictionaryType,
        primaryTargetFile: java.io.File,
        onProgress: (percent: Int, statusText: String) -> Unit
    ): Result<Pair<java.io.File, Int>> {
        val prebuiltUrl = type.prebuiltBinaryUrl
        val ctx = currentCoroutineContext()
        ctx.ensureActive()
        onProgress(8, "${type.displayName} ビルド済み辞書を確認中...")

        return executePrebuiltDownloadWithRetries(
            urlStr = prebuiltUrl,
            actionLabel = "${type.displayName} ビルド済み辞書"
        ) { activeConn, payloadStream ->
            ctx.ensureActive()
            val contentLength = activeConn.contentLengthLong
            val isGzipped = prebuiltUrl.endsWith(".gz", ignoreCase = true) ||
                activeConn.contentEncoding?.equals("gzip", ignoreCase = true) == true
            val estUncompressedTotal = if (contentLength > 0L) {
                if (isGzipped) contentLength * 3L else contentLength
            } else {
                0L
            }
            val counting = CountingInputStream(payloadStream, estUncompressedTotal) { bytesRead, totalLen ->
                val pct = if (totalLen > 0L) {
                    10 + ((bytesRead.toDouble() / totalLen.toDouble()) * 80.0).toInt()
                } else {
                    25
                }
                onProgress(
                    pct.coerceIn(10, 90),
                    "${type.displayName} ビルド済み辞書を取得中 (${bytesRead / 1024} KB)..."
                )
            }
            val bounded = HttpsDownloadGuard.BoundedInputStream(
                counting,
                256L * 1024L * 1024L,
                prebuiltUrl
            )
            val installResult = bounded.use { stream ->
                MmapDictionaryCompiler.installPrebuiltBinaryStream(
                    binaryStream = stream,
                    targetFile = primaryTargetFile,
                    isCancelled = { !ctx.isActive }
                )
            }
            if (installResult.isFailure) {
                val failure = installResult.exceptionOrNull()
                if (failure is CancellationException) throw failure
                return@executePrebuiltDownloadWithRetries Result.failure(
                    failure ?: IllegalStateException("${type.displayName} ビルド済み辞書のインストールに失敗しました")
                )
            }
            val tokenCount = installResult.getOrDefault(0)
            if (tokenCount <= 0) {
                Result.failure(IllegalStateException("${type.displayName} のビルド済み辞書が空でした"))
            } else {
                Result.success(primaryTargetFile to tokenCount)
            }
        }
    }

    private fun finalizeInstalledBinary(
        type: DictionaryType,
        effectiveTargetFile: java.io.File,
        totalTokens: Int,
        engine: KanaKanjiEngine,
        onProgress: (percent: Int, statusText: String) -> Unit
    ): Result<Int> {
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
        Log.i(TAG, "Completed ${type.displayName}: $totalTokens tokens installed at ${effectiveTargetFile.absolutePath}")
        return Result.success(totalTokens)
    }

    suspend fun downloadDictionary(
        type: DictionaryType,
        onProgress: (percent: Int, statusText: String) -> Unit
    ): Result<Int> = withContext(Dispatchers.IO) {
        try {
            if (type == DictionaryType.ENGLISH_LEXICON) {
                return@withContext downloadPrebuiltEnglishLexicon(type, onProgress)
            }
            Log.i(TAG, "Starting prebuilt download for ${type.displayName} (${type.id})")
            onProgress(5, "${type.displayName} を準備中...")

            val engine = KanaKanjiEngine.getInstance(context)
            val primaryTargetFile = getDictFileForWrite(type)

            val prebuiltResult = downloadPrebuiltBinary(type, primaryTargetFile, onProgress)
            if (prebuiltResult.isFailure) {
                val failure = prebuiltResult.exceptionOrNull()
                if (failure is CancellationException) throw failure
                return@withContext Result.failure(
                    failure ?: IllegalStateException("${type.displayName} ビルド済み辞書の取得に失敗しました")
                )
            }
            val (installedFile, tokenCount) = prebuiltResult.getOrThrow()
            finalizeInstalledBinary(
                type = type,
                effectiveTargetFile = installedFile,
                totalTokens = tokenCount,
                engine = engine,
                onProgress = onProgress
            )
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            Log.e(TAG, "Failed downloading prebuilt ${type.displayName}: ${t.message}", t)
            val ex = if (t is Exception) t else RuntimeException(t.message ?: t.javaClass.simpleName, t)
            Result.failure(ex)
        }
    }

    suspend fun downloadAllDictionaries(
        onProgress: (percent: Int, statusText: String) -> Unit
    ): Result<Int> = downloadAllDictionaries(
        targetTypes = DictionaryType.values().toList(),
        onDictProgress = null,
        onProgress = onProgress
    )

    suspend fun downloadAllDictionaries(
        targetTypes: List<DictionaryType> = DictionaryType.values().toList(),
        onDictProgress: ((dictId: String, dictPercent: Int, dictStatus: String, pendingIds: Set<String>, completedCount: Int) -> Unit)? = null,
        onProgress: (percent: Int, statusText: String) -> Unit
    ): Result<Int> = withContext(Dispatchers.IO) {
        try {
            val allTypes = targetTypes.distinct()
            if (allTypes.isEmpty()) {
                onProgress(100, "ビルド済み辞書はすべて最新です")
                return@withContext Result.success(0)
            }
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
                onProgress(stepBase, "ビルド済み辞書を取得中 (${idx + 1}/${allTypes.size}): ${type.displayName}")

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
                val msg = "一部のビルド済み辞書の取得に失敗しました (${failedDicts.joinToString("・")})$reasonSuffix"
                onProgress(100, msg)
                Result.failure(IllegalStateException(msg))
            } else {
                onProgress(100, "ビルド済み辞書のインストールが完了しました (計 ${grandTotal}語)")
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
}
