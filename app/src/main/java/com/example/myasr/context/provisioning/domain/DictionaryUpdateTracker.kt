package com.example.myasr.context.provisioning.domain

import com.example.myasr.AsrApp
import com.example.myasr.MainActivity
import com.example.myasr.context.kanakanji.domain.KanaKanjiEngine
import com.example.myasr.context.provisioning.infrastructure.DictionaryType
import com.example.myasr.context.provisioning.infrastructure.MultiDictionaryManager

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.URL
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

enum class DictUpdateState {
    NOT_INSTALLED,
    UP_TO_DATE,
    UPDATE_AVAILABLE,
    INSTALLED_REMOTE_UNKNOWN
}

data class DictionaryStatusInfo(
    val sourceId: String,
    val displayName: String,
    val isInstalled: Boolean,
    val wordCount: Int,
    val localUpdatedAtMillis: Long,
    val remoteUpdatedAtMillis: Long,
    val state: DictUpdateState,
    val isPrebuiltPublished: Boolean = true
) {
    fun formatLocalDate(): String {
        if (!isInstalled || localUpdatedAtMillis <= 0L) return "未導入"
        return DictionaryUpdateTracker.formatDateMillis(localUpdatedAtMillis, "未導入")
    }

    fun formatRemoteDate(): String {
        if (remoteUpdatedAtMillis <= 0L) return "未確認"
        return DictionaryUpdateTracker.formatDateMillis(remoteUpdatedAtMillis, "未確認")
    }

    fun formatComparisonLine(): String {
        val localStr = formatLocalDate()
        if (!isPrebuiltPublished) {
            return "端末更新: $localStr  ｜  配信状態: 準備中"
        }
        val remoteStr = formatRemoteDate()
        val suffix = when (state) {
            DictUpdateState.UPDATE_AVAILABLE -> " (要更新)"
            DictUpdateState.UP_TO_DATE -> " (最新)"
            else -> ""
        }
        return "端末更新: $localStr  ｜  配信最新: $remoteStr$suffix"
    }
}

data class PrebuiltChannelMetadata(
    val publishedAtMs: Long,
    val assetSourceIds: Set<String>?
) {
    fun publishedMillisForSource(sourceId: String): Long {
        if (publishedAtMs <= 0L) return 0L
        if (assetSourceIds != null) {
            val expectedKeys = DictionaryUpdateTracker.metadataAssetKeysForSource(sourceId)
            if (expectedKeys.none { it in assetSourceIds }) return 0L
        }
        return publishedAtMs
    }
}

private sealed class PrebuiltFetchResult {
    data class Found(val metadata: PrebuiltChannelMetadata) : PrebuiltFetchResult()
    object NotFound : PrebuiltFetchResult()
    object NetworkError : PrebuiltFetchResult()
}

class DictionaryUpdateTracker(private val context: Context) {

    companion object {
        private const val TAG = "DictUpdateTracker"
        private const val PREFS_NAME = "dictionary_update_metadata"
        private const val KEY_LAST_CHECK_MS = "last_remote_check_ms"
        private const val KEY_LAST_NOTIFIED_REMOTE_MS = "last_notified_remote_ms"
        private const val PREFIX_LOCAL_UPDATED_MS = "local_updated_ms_"
        private const val PREFIX_REMOTE_UPDATED_MS = "remote_updated_ms_"
        private const val PREFIX_PREBUILT_PUBLISHED = "prebuilt_published_"

        const val BASE_DICT_ID = "base_dictionary"
        const val BASE_DICT_DISPLAY_NAME = "Mozc 基本・標準語彙 (コア辞書)"

        // Auto-check interval: 6 hours
        const val AUTO_CHECK_INTERVAL_MS = 6L * 60L * 60L * 1000L

        private const val NOTIFICATION_CHANNEL_ID = "dictionary_update_channel"
        private const val NOTIFICATION_ID = 4102

        private val LEXICON_METADATA_PUBLISHED_MS_REGEX = Regex(""""publishedAtMs"\s*:\s*(\d+)""")
        private val LEXICON_METADATA_ASSETS_START_REGEX = Regex(""""assets"\s*:\s*\{""")

        fun metadataAssetKeysForSource(sourceId: String): Set<String> {
            return when (sourceId) {
                DictionaryType.ENGLISH_LEXICON.id -> setOf("english_lexicon", "caseLexiconGz", "caseLexicon")
                else -> setOf(sourceId)
            }
        }

        fun getPrebuiltMetadataEndpoint(sourceId: String): String? {
            return when (sourceId) {
                DictionaryType.MOZC_GENERAL.id,
                DictionaryType.SUDACHIDICT.id,
                DictionaryType.PLACE_NAMES.id,
                DictionaryType.PERSONAL_NAMES.id,
                DictionaryType.EMOJI_SYMBOLS.id ->
                    "https://github.com/kenichikurihara/jotinput/releases/download/lexicon-jp-latest/jp-lexicon-metadata.json"
                DictionaryType.JAWIKI.id ->
                    "https://github.com/kenichikurihara/jotinput/releases/download/lexicon-jawiki-latest/jawiki-lexicon-metadata.json"
                DictionaryType.ENGLISH_LEXICON.id ->
                    "https://github.com/kenichikurihara/jotinput/releases/download/lexicon-latest/lexicon-metadata.json"
                else -> null
            }
        }

        fun getAllSourceIds(): List<String> = DictionaryType.values().map { it.id }

        fun parseLexiconMetadataPublishedMillis(jsonContent: String): Long {
            val match = LEXICON_METADATA_PUBLISHED_MS_REGEX.find(jsonContent) ?: return 0L
            val parsed = match.groupValues[1].toLongOrNull() ?: return 0L
            return if (parsed > 0L) parsed else 0L
        }

        /**
         * Strict Prebuilt-Only policy: updates and freshness are determined exclusively from
         * published prebuilt release metadata (no fallback to raw upstream commits or APIs).
         */
        fun resolveEffectiveRemoteMillis(prebuiltMillis: Long): Long {
            return if (prebuiltMillis > 0L) prebuiltMillis else 0L
        }

        /**
         * Selects only published prebuilt dictionaries that are either not installed yet
         * or have a newer prebuilt release available (`UPDATE_AVAILABLE`).
         * Unpublished prebuilt dictionaries (`!isPrebuiltPublished`) and already up-to-date
         * dictionaries are excluded so bulk downloads stay strictly Prebuilt-Only and idempotent.
         */
        fun selectBulkDownloadSourceIds(statuses: List<DictionaryStatusInfo>): List<String> {
            return statuses
                .filter { it.isPrebuiltPublished && (!it.isInstalled || it.state == DictUpdateState.UPDATE_AVAILABLE) }
                .map { it.sourceId }
                .distinct()
        }

        fun parsePrebuiltChannelMetadata(jsonContent: String): PrebuiltChannelMetadata {
            val publishedAtMs = parseLexiconMetadataPublishedMillis(jsonContent)
            val assetSourceIds = extractTopLevelAssetsKeys(jsonContent)
            return PrebuiltChannelMetadata(
                publishedAtMs = publishedAtMs,
                assetSourceIds = assetSourceIds
            )
        }

        private fun skipJsonWhitespace(s: String, start: Int): Int {
            var i = start
            while (i < s.length && s[i].isWhitespace()) i++
            return i
        }

        private fun readJsonString(s: String, quoteIdx: Int): Pair<String, Int>? {
            if (quoteIdx >= s.length || s[quoteIdx] != '"') return null
            val sb = StringBuilder()
            var i = quoteIdx + 1
            while (i < s.length) {
                val ch = s[i]
                if (ch == '"') {
                    return sb.toString() to (i + 1)
                }
                if (ch == '\\') {
                    i++
                    if (i >= s.length) return null
                    when (val esc = s[i]) {
                        '"', '\\', '/' -> sb.append(esc)
                        'b' -> sb.append('\b')
                        'f' -> sb.append('\u000C')
                        'n' -> sb.append('\n')
                        'r' -> sb.append('\r')
                        't' -> sb.append('\t')
                        'u' -> {
                            if (i + 4 >= s.length) return null
                            val hex = s.substring(i + 1, i + 5)
                            val code = hex.toIntOrNull(16) ?: return null
                            sb.append(code.toChar())
                            i += 4
                        }
                        else -> sb.append(esc)
                    }
                    i++
                } else {
                    sb.append(ch)
                    i++
                }
            }
            return null
        }

        private fun skipJsonValue(s: String, start: Int): Int {
            var i = skipJsonWhitespace(s, start)
            if (i >= s.length) return i
            return when (s[i]) {
                '"' -> readJsonString(s, i)?.second ?: s.length
                '{', '[' -> {
                    var depth = 0
                    while (i < s.length) {
                        val c = s[i]
                        if (c == '"') {
                            i = readJsonString(s, i)?.second ?: return s.length
                            continue
                        }
                        if (c == '{' || c == '[') depth++
                        else if (c == '}' || c == ']') {
                            depth--
                            if (depth == 0) return i + 1
                        }
                        i++
                    }
                    s.length
                }
                else -> {
                    while (i < s.length && s[i] != ',' && s[i] != '}' && s[i] != ']' && !s[i].isWhitespace()) {
                        i++
                    }
                    i
                }
            }
        }

        private fun extractTopLevelAssetsKeys(jsonContent: String): Set<String>? {
            var i = skipJsonWhitespace(jsonContent, 0)
            if (i >= jsonContent.length || jsonContent[i] != '{') {
                val match = LEXICON_METADATA_ASSETS_START_REGEX.find(jsonContent) ?: return null
                return parseObjectTopLevelKeys(jsonContent, match.range.last + 1)
            }
            i = skipJsonWhitespace(jsonContent, i + 1)
            while (i < jsonContent.length) {
                if (jsonContent[i] == '}') return null
                val (key, afterKey) = readJsonString(jsonContent, i) ?: return null
                val colonIdx = skipJsonWhitespace(jsonContent, afterKey)
                if (colonIdx >= jsonContent.length || jsonContent[colonIdx] != ':') return null
                val valStart = skipJsonWhitespace(jsonContent, colonIdx + 1)
                if (valStart >= jsonContent.length) return null
                if (key == "assets" && jsonContent[valStart] == '{') {
                    return parseObjectTopLevelKeys(jsonContent, valStart + 1)
                }
                val afterVal = skipJsonValue(jsonContent, valStart)
                val commaOrEnd = skipJsonWhitespace(jsonContent, afterVal)
                if (commaOrEnd >= jsonContent.length) return null
                if (jsonContent[commaOrEnd] == '}') return null
                if (jsonContent[commaOrEnd] != ',') return null
                i = skipJsonWhitespace(jsonContent, commaOrEnd + 1)
            }
            return null
        }

        private fun parseObjectTopLevelKeys(jsonContent: String, bodyStart: Int): Set<String> {
            val keys = LinkedHashSet<String>()
            var i = skipJsonWhitespace(jsonContent, bodyStart)
            while (i < jsonContent.length) {
                if (jsonContent[i] == '}') return keys
                val (entryKey, afterKey) = readJsonString(jsonContent, i) ?: break
                keys.add(entryKey)
                val colonIdx = skipJsonWhitespace(jsonContent, afterKey)
                if (colonIdx >= jsonContent.length || jsonContent[colonIdx] != ':') break
                val valStart = skipJsonWhitespace(jsonContent, colonIdx + 1)
                val afterVal = skipJsonValue(jsonContent, valStart)
                val commaOrEnd = skipJsonWhitespace(jsonContent, afterVal)
                if (commaOrEnd >= jsonContent.length || jsonContent[commaOrEnd] == '}') break
                if (jsonContent[commaOrEnd] != ',') break
                i = skipJsonWhitespace(jsonContent, commaOrEnd + 1)
            }
            return keys
        }

        fun parseIso8601ToMillis(isoString: String): Long {
            val trimmed = isoString.trim()
            if (trimmed.isEmpty()) return 0L

            val patterns = arrayOf(
                "yyyy-MM-dd'T'HH:mm:ss'Z'",
                "yyyy-MM-dd'T'HH:mm:ss.SSS'Z'",
                "yyyy-MM-dd'T'HH:mm:ssXXX",
                "yyyy-MM-dd'T'HH:mm:ss.SSSXXX"
            )
            for (pattern in patterns) {
                try {
                    val sdf = SimpleDateFormat(pattern, Locale.US)
                    if (pattern.endsWith("'Z'")) {
                        sdf.timeZone = TimeZone.getTimeZone("UTC")
                    }
                    val parsed = sdf.parse(trimmed)
                    if (parsed != null && parsed.time > 0L) {
                        return parsed.time
                    }
                } catch (_: Exception) {
                }
            }
            return 0L
        }

        fun evaluateUpdateState(
            isInstalled: Boolean,
            localUpdatedAtMillis: Long,
            remoteUpdatedAtMillis: Long
        ): DictUpdateState {
            if (!isInstalled) return DictUpdateState.NOT_INSTALLED
            if (remoteUpdatedAtMillis <= 0L) return DictUpdateState.INSTALLED_REMOTE_UNKNOWN
            return if (remoteUpdatedAtMillis > localUpdatedAtMillis) {
                DictUpdateState.UPDATE_AVAILABLE
            } else {
                DictUpdateState.UP_TO_DATE
            }
        }

        fun formatDateMillis(
            millis: Long,
            fallback: String = "未確認",
            timeZone: TimeZone = TimeZone.getTimeZone("Asia/Tokyo")
        ): String {
            if (millis <= 0L) return fallback
            val sdf = SimpleDateFormat("yyyy/MM/dd", Locale.US)
            sdf.timeZone = timeZone
            return sdf.format(Date(millis))
        }
    }

    private val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    /**
     * Records that a dictionary was freshly downloaded/updated on the device.
     */
    fun markDictionaryUpdated(sourceId: String, timestampMillis: Long = System.currentTimeMillis()) {
        val remoteMillis = getRemoteUpdatedAtMillis(sourceId)
        val effectiveMillis = maxOf(timestampMillis, remoteMillis)
        prefs.edit()
            .putLong(PREFIX_LOCAL_UPDATED_MS + sourceId, effectiveMillis)
            .apply()
        Log.i(TAG, "Marked dictionary '$sourceId' updated at ${formatDateMillis(effectiveMillis)}")
    }

    /**
     * Clears local update timestamp when a dictionary is deleted.
     */
    fun clearLocalUpdatedAt(sourceId: String) {
        prefs.edit()
            .remove(PREFIX_LOCAL_UPDATED_MS + sourceId)
            .apply()
    }

    /**
     * Returns the local installation/update timestamp for a dictionary.
     * If the dictionary is already installed on disk from before this tracker existed,
     * falls back to the file's lastModified() timestamp and persists it.
     */
    fun getLocalUpdatedAtMillis(sourceId: String, isInstalled: Boolean): Long {
        if (!isInstalled) return 0L
        val stored = prefs.getLong(PREFIX_LOCAL_UPDATED_MS + sourceId, 0L)
        if (stored > 0L) return stored

        val fallbackFileMillis = when (sourceId) {
            BASE_DICT_ID, DictionaryType.MOZC_GENERAL.id -> {
                val engine = KanaKanjiEngine.getInstance(context)
                val manager = AsrApp.instanceOrNull?.multiDictionaryManager ?: MultiDictionaryManager(context)
                val f1 = manager.getDictFile(DictionaryType.MOZC_GENERAL)
                if (f1.exists() && f1.length() > 64L) f1.lastModified()
                else {
                    val f2 = engine.getSystemDictionaryBinFile()
                    if (f2.exists() && f2.length() > 64L) f2.lastModified()
                    else {
                        val f3 = engine.getBaseDictionaryFile()
                        if (f3.exists() && f3.length() > 0L) f3.lastModified() else 0L
                    }
                }
            }
            else -> {
                val type = DictionaryType.fromId(sourceId)
                if (type != null) {
                    val dictFile = (AsrApp.instanceOrNull?.multiDictionaryManager ?: MultiDictionaryManager(context)).getDictFile(type)
                    if (dictFile.exists() && dictFile.length() > 0L) dictFile.lastModified() else 0L
                } else 0L
            }
        }
        val resolved = if (fallbackFileMillis > 0L) fallbackFileMillis else System.currentTimeMillis()
        prefs.edit().putLong(PREFIX_LOCAL_UPDATED_MS + sourceId, resolved).apply()
        return resolved
    }

    fun getRemoteUpdatedAtMillis(sourceId: String): Long {
        return prefs.getLong(PREFIX_REMOTE_UPDATED_MS + sourceId, 0L)
    }

    fun setRemoteUpdatedAtMillis(sourceId: String, remoteMillis: Long) {
        if (remoteMillis > 0L) {
            prefs.edit().putLong(PREFIX_REMOTE_UPDATED_MS + sourceId, remoteMillis).apply()
        }
    }

    fun clearRemoteUpdatedAtMillis(sourceId: String) {
        prefs.edit().remove(PREFIX_REMOTE_UPDATED_MS + sourceId).apply()
    }

    fun isPrebuiltPublished(sourceId: String): Boolean {
        return prefs.getBoolean(PREFIX_PREBUILT_PUBLISHED + sourceId, true)
    }

    fun setPrebuiltPublished(sourceId: String, published: Boolean) {
        prefs.edit().putBoolean(PREFIX_PREBUILT_PUBLISHED + sourceId, published).apply()
    }

    fun getLastCheckTimestampMillis(): Long {
        return prefs.getLong(KEY_LAST_CHECK_MS, 0L)
    }

    /**
     * Builds the current status snapshot for a single dictionary source.
     */
    fun getStatusInfo(sourceId: String): DictionaryStatusInfo {
        val manager = AsrApp.instanceOrNull?.multiDictionaryManager ?: MultiDictionaryManager(context)

        val type = if (sourceId == BASE_DICT_ID) DictionaryType.MOZC_GENERAL else DictionaryType.fromId(sourceId)
        val wordCount = if (type != null) manager.getWordCount(type) else 0
        val isInstalled = wordCount > 0
        val displayName = type?.displayName ?: sourceId

        val localMs = getLocalUpdatedAtMillis(sourceId, isInstalled)
        val published = isPrebuiltPublished(sourceId)
        val remoteMs = if (published) getRemoteUpdatedAtMillis(sourceId) else 0L
        val state = evaluateUpdateState(isInstalled, localMs, remoteMs)

        return DictionaryStatusInfo(
            sourceId = sourceId,
            displayName = displayName,
            isInstalled = isInstalled,
            wordCount = wordCount,
            localUpdatedAtMillis = localMs,
            remoteUpdatedAtMillis = remoteMs,
            state = state,
            isPrebuiltPublished = published
        )
    }

    /**
     * Returns status snapshots for all 7 Prebuilt-Only dictionaries (6 JP + 1 EN).
     */
    fun getAllStatusInfo(): List<DictionaryStatusInfo> {
        return getAllSourceIds().map { getStatusInfo(it) }
    }

    /**
     * Returns whether an automatic remote check should run now.
     */
    fun shouldAutoCheck(nowMillis: Long = System.currentTimeMillis()): Boolean {
        val lastCheck = getLastCheckTimestampMillis()
        if (lastCheck <= 0L || (nowMillis - lastCheck) >= AUTO_CHECK_INTERVAL_MS) {
            return true
        }
        // Only re-check when a published prebuilt source is still missing its remote timestamp
        return getAllSourceIds().any { isPrebuiltPublished(it) && getRemoteUpdatedAtMillis(it) <= 0L }
    }

    /**
     * Asynchronously fetches the latest prebuilt release metadata for all dictionaries from GitHub Releases.
     * Posts an Android notification if new updates are discovered for installed dictionaries.
     */
    suspend fun checkRemoteUpdates(
        force: Boolean = false,
        postSystemNotification: Boolean = true
    ): List<DictionaryStatusInfo> = withContext(Dispatchers.IO) {
        val now = System.currentTimeMillis()
        if (!force && !shouldAutoCheck(now)) {
            return@withContext getAllStatusInfo()
        }

        val sourceIds = getAllSourceIds()
        val prebuiltEndpoints = sourceIds.mapNotNull { getPrebuiltMetadataEndpoint(it) }.distinct()
        var anyFetched = false

        coroutineScope {
            val prebuiltJobs = prebuiltEndpoints.associateWith { prebuiltUrl ->
                async { fetchPrebuiltChannelMetadata(prebuiltUrl) }
            }
            val prebuiltResults = prebuiltJobs.mapValues { (_, deferred) -> deferred.await() }

            for (sourceId in sourceIds) {
                val endpoint = getPrebuiltMetadataEndpoint(sourceId) ?: continue
                when (val fetchResult = prebuiltResults[endpoint]) {
                    is PrebuiltFetchResult.Found -> {
                        val ms = resolveEffectiveRemoteMillis(fetchResult.metadata.publishedMillisForSource(sourceId))
                        if (ms > 0L) {
                            setRemoteUpdatedAtMillis(sourceId, ms)
                            setPrebuiltPublished(sourceId, true)
                        } else {
                            clearRemoteUpdatedAtMillis(sourceId)
                            setPrebuiltPublished(sourceId, false)
                        }
                        anyFetched = true
                    }
                    PrebuiltFetchResult.NotFound -> {
                        clearRemoteUpdatedAtMillis(sourceId)
                        setPrebuiltPublished(sourceId, false)
                        anyFetched = true
                    }
                    PrebuiltFetchResult.NetworkError, null -> {
                        // Offline or transient network error: preserve existing cached metadata
                    }
                }
            }
        }

        if (anyFetched) {
            prefs.edit().putLong(KEY_LAST_CHECK_MS, System.currentTimeMillis()).apply()
        }

        val statuses = getAllStatusInfo()
        if (postSystemNotification) {
            notifyIfNewUpdatesAvailable(statuses)
        }
        statuses
    }

    private fun fetchPrebuiltChannelMetadata(urlStr: String): PrebuiltFetchResult {
        var conn: HttpURLConnection? = null
        return try {
            var currentUrl = urlStr
            var redirectCount = 0
            while (true) {
                val url = URL(currentUrl)
                if (!url.protocol.equals("https", ignoreCase = true)) {
                    Log.w(TAG, "Refusing non-HTTPS prebuilt metadata URL: ${url.protocol}")
                    return PrebuiltFetchResult.NetworkError
                }
                val candidate = (url.openConnection() as HttpURLConnection).apply {
                    instanceFollowRedirects = false
                    connectTimeout = 8000
                    readTimeout = 8000
                    requestMethod = "GET"
                    setRequestProperty("User-Agent", "JotInput-Android/1.0")
                    setRequestProperty("Accept", "application/json")
                }
                val code = candidate.responseCode
                if (code == HttpURLConnection.HTTP_MOVED_PERM ||
                    code == HttpURLConnection.HTTP_MOVED_TEMP ||
                    code == HttpURLConnection.HTTP_SEE_OTHER ||
                    code == 307 ||
                    code == 308
                ) {
                    val location = candidate.getHeaderField("Location")
                    candidate.disconnect()
                    if (location.isNullOrBlank() || redirectCount >= 5) {
                        return PrebuiltFetchResult.NetworkError
                    }
                    currentUrl = URL(url, location).toString()
                    redirectCount++
                    continue
                }
                conn = candidate
                break
            }

            val code = conn!!.responseCode
            if (code == HttpURLConnection.HTTP_NOT_FOUND || code == HttpURLConnection.HTTP_GONE) {
                return PrebuiltFetchResult.NotFound
            }
            if (code != HttpURLConnection.HTTP_OK) {
                return PrebuiltFetchResult.NetworkError
            }

            val content = StringBuilder()
            var totalChars = 0
            BufferedReader(InputStreamReader(conn.inputStream, Charsets.UTF_8)).use { reader ->
                val buf = CharArray(4096)
                while (totalChars < 262144) {
                    val read = reader.read(buf)
                    if (read == -1) break
                    content.append(buf, 0, read)
                    totalChars += read
                }
            }
            val parsed = parsePrebuiltChannelMetadata(content.toString())
            if (parsed.publishedAtMs > 0L) {
                PrebuiltFetchResult.Found(parsed)
            } else {
                PrebuiltFetchResult.NetworkError
            }
        } catch (e: Exception) {
            Log.d(TAG, "Prebuilt metadata fetch failed ($urlStr): ${e.message}")
            PrebuiltFetchResult.NetworkError
        } finally {
            try {
                conn?.disconnect()
            } catch (_: Exception) {
            }
        }
    }

    private fun notifyIfNewUpdatesAvailable(statuses: List<DictionaryStatusInfo>) {
        val outdatedList = statuses.filter {
            it.isPrebuiltPublished && it.state == DictUpdateState.UPDATE_AVAILABLE
        }
        if (outdatedList.isEmpty()) return

        val maxRemoteMillis = outdatedList.maxOfOrNull { it.remoteUpdatedAtMillis } ?: 0L
        val lastNotifiedMillis = prefs.getLong(KEY_LAST_NOTIFIED_REMOTE_MS, 0L)
        if (maxRemoteMillis <= lastNotifiedMillis) {
            return // Already notified the user for this wave of dictionary updates
        }

        // Record that we processed notification for this remote update timestamp
        prefs.edit().putLong(KEY_LAST_NOTIFIED_REMOTE_MS, maxRemoteMillis).apply()

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            if (ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
                Log.i(TAG, "POST_NOTIFICATIONS not granted; relying on in-app dictionary update banner.")
                return
            }
        }

        try {
            val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && nm != null) {
                val channel = NotificationChannel(
                    NOTIFICATION_CHANNEL_ID,
                    "辞書アップデート通知",
                    NotificationManager.IMPORTANCE_DEFAULT
                ).apply {
                    description = "新しいビルド済み変換辞書が公開された際に通知します"
                }
                nm.createNotificationChannel(channel)
            }

            val namesPreview = outdatedList.take(2).joinToString("・") { it.displayName.substringBefore(" ") }
            val extraCount = (outdatedList.size - 2).coerceAtLeast(0)
            val namesSummary = if (extraCount > 0) "${namesPreview} ほか${extraCount}件" else namesPreview
            val latestDateStr = formatDateMillis(maxRemoteMillis)

            val launchIntent = Intent(context, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            }
            val pendingIntentFlags = PendingIntent.FLAG_UPDATE_CURRENT or
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) PendingIntent.FLAG_IMMUTABLE else 0
            val pendingIntent = PendingIntent.getActivity(context, 0, launchIntent, pendingIntentFlags)

            val notification = NotificationCompat.Builder(context, NOTIFICATION_CHANNEL_ID)
                .setSmallIcon(android.R.drawable.stat_sys_download_done)
                .setContentTitle("ビルド済み変換辞書の更新があります (${outdatedList.size}件)")
                .setContentText("$namesSummary に最新版 ($latestDateStr) が公開されています。タップして更新できます。")
                .setStyle(
                    NotificationCompat.BigTextStyle().bigText(
                        "$namesSummary に最新版 ($latestDateStr) が公開されています。JotInputを開いてワンタップで最新辞書へ更新できます。"
                    )
                )
                .setPriority(NotificationCompat.PRIORITY_DEFAULT)
                .setContentIntent(pendingIntent)
                .setAutoCancel(true)
                .build()

            NotificationManagerCompat.from(context).notify(NOTIFICATION_ID, notification)
            Log.i(TAG, "Posted system notification for ${outdatedList.size} outdated prebuilt dictionaries.")
        } catch (e: Exception) {
            Log.w(TAG, "Could not post dictionary update notification: ${e.message}")
        }
    }
}
