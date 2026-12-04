package com.example.myasr.context.speech.domain

import java.io.BufferedInputStream
import java.io.DataInputStream
import java.io.File
import java.io.InputStream
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.ShortBuffer
import java.nio.channels.FileChannel
import java.nio.charset.StandardCharsets

/**
 * Coarse grammatical POS roles mapped 1-to-1 from Mozc OSS `id.def` (POS IDs 0..2671).
 * Ordinals MUST match `tools/build_jp_morph_lexicon.py` (`ROLE_ORDINAL`).
 */
enum class MorphPosRole {
    BOS_EOS,          // 0
    CONJ_PARTICLE,    // 1  接続助詞 (ので, から, けど, けれど, けれども, のに, が, て, ば, ...)
    CASE_PARTICLE,    // 2  格助詞 (が, を, に, へ, と, から, より, で, について, ...)
    FINAL_PARTICLE,   // 3  終助詞 (ね, よ, か, な, わ, ぞ, ぜ, かな, ...)
    BOUND_PARTICLE,   // 4  係助詞 / 副助詞 / 連体化 / 並立助詞 (は, も, こそ, さえ, しか, の, まで, だけ, ばかり, ...)
    OTHER_PARTICLE,   // 5  その他助詞
    AUX_TARA,         // 6  助動詞 特殊・タ 仮定形 (たら / だら)
    AUX_NARA,         // 7  助動詞 特殊・ダ 仮定形 (なら)
    AUX_VERB,         // 8  その他助動詞 (です, ます, た, だ, ない, れる, られる, よう, たい, ...)
    CONNECTIVE,       // 9  接続詞 (しかし, そして, また, または, まずは, しかしながら, ...)
    FILLER,           // 10 フィラー
    INTERJ,           // 11 感動詞
    RENTAISHI,        // 12 連体詞 (この, その, あの, どの, ある, 大きな, ...)
    ADVERB,           // 13 副詞
    PREFIX,           // 14 接頭詞
    VERB_BASE,        // 15 動詞 自立 基本形
    VERB_OTHER,       // 16 その他動詞 (連用形, 未然形, 仮定形, 非自立, サ変, 接尾, ...)
    ADJ_BASE,         // 17 形容詞 基本形
    ADJ_OTHER,        // 18 その他形容詞
    PRONOUN,          // 19 名詞 代名詞 (そこ, ここ, あそこ, どこ, これ, それ, ...)
    NOUN_NON_INDEP,   // 20 名詞 非自立 (もの, こと, ため, の, よう, ところ, ...)
    NOUN_SUFFIX,      // 21 名詞 接尾 (さん, 点, 円, 個, 後, ...)
    NOUN_GENERAL,     // 22 一般名詞・固有名詞・サ変名詞等
    SYMBOL,           // 23 記号
    OTHER             // 24 その他
}

/**
 * Pure-domain abstraction over Mozc's 2672 x 2672 bigram connection cost matrix.
 */
interface MorphologicalTransitionMatrix {
    val matrixSize: Int
    fun getTransitionCost(leftRid: Int, rightLid: Int): Int
}

/**
 * A single segmented morpheme token produced by [JapaneseMorphologicalAnalyzer].
 */
data class MorphToken(
    val start: Int,
    val end: Int,
    val surface: String,
    val lid: Int,
    val rid: Int,
    val leftRole: MorphPosRole,
    val rightRole: MorphPosRole
)

/**
 * Pure-domain, corpus-driven Japanese morphological analyzer using Mozc OSS surface lexicon
 * (`speech/jp_morph_lexicon.bin`) + Mozc 2D bigram connection cost matrix (`connection_data.bin`).
 *
 * Performs O(N * L) Viterbi lattice decoding on raw ASR text so punctuation, clause boundaries,
 * and spoken punctuation commands are disambiguated grammatically rather than via surface substrings.
 */
object JapaneseMorphologicalAnalyzer {

    // Verified Mozc id.def POS IDs
    const val POS_BOS_EOS = 0
    const val POS_AUX_TARA = 140
    const val POS_AUX_DARA = 141
    const val POS_AUX_TA_PAST_BASE = 142
    const val POS_AUX_NARA = 162
    const val POS_CONJ_KARA = 330
    const val POS_CONJ_KEDO = 334
    const val POS_CONJ_KEREDO = 336
    const val POS_CONJ_KEREDOMO = 337
    const val POS_CONJ_NODE = 359
    const val POS_CONJ_NONI = 360
    const val POS_CASE_KARA = 368
    const val POS_CASE_NI = 372
    const val POS_NOUN_GENERAL = 1851
    const val POS_NOUN_NON_INDEP_NO = 2080
    const val POS_SYMBOL_GENERAL = 2644
    const val POS_SYMBOL_PERIOD = 2652
    const val POS_SYMBOL_CLOSE_BRACKET = 2655
    const val POS_SYMBOL_OPEN_BRACKET = 2656
    const val POS_SYMBOL_COMMA = 2658

    private const val LEXICON_RESOURCE_PATH = "speech/jp_morph_lexicon.bin"
    private const val MAGIC_JMOR = 0x524F4D4A // "JMOR" little-endian
    private const val EXPECTED_VERSION = 1
    private const val MAGIC_MOZC = 0x4D4F5A43 // "MOZC" little-endian
    private const val DEFAULT_CONN_INVALID_COST = 30000

    private class LexiconSnapshot(
        val posRoleTable: Array<MorphPosRole>,
        val entries: HashMap<String, LongArray>,
        val maxSurfaceLength: Int
    )

    private class MmapTransitionMatrix(
        override val matrixSize: Int,
        private val buffer: ShortBuffer,
        private val channel: FileChannel,
        private val raf: RandomAccessFile
    ) : MorphologicalTransitionMatrix {
        override fun getTransitionCost(leftRid: Int, rightLid: Int): Int {
            if (leftRid < 0 || leftRid >= matrixSize || rightLid < 0 || rightLid >= matrixSize) {
                return DEFAULT_CONN_INVALID_COST
            }
            val raw = buffer.get(leftRid * matrixSize + rightLid)
            return raw.toInt() and 0xFFFF
        }
    }

    private class LatticeNode(
        val start: Int,
        val end: Int,
        val surface: String,
        val lid: Int,
        val rid: Int,
        val totalCost: Int,
        val prev: LatticeNode?
    )

    private val lexiconLock = Any()
    private val matrixLock = Any()

    @Volatile
    private var lexiconSnapshot: LexiconSnapshot? = null

    @Volatile
    private var lexiconLoadAttempted: Boolean = false

    @Volatile
    private var externalMatrixProvider: (() -> MorphologicalTransitionMatrix?)? = null

    @Volatile
    private var fallbackMmapMatrix: MorphologicalTransitionMatrix? = null

    @Volatile
    private var fallbackMatrixAttempted: Boolean = false

    @Volatile
    private var forceUnavailableForTesting: Boolean = false

    /**
     * Registers a transition matrix provider (e.g. from `AsrApp` delegating to
     * `KanaKanjiEngine` / `ConnectionDataManager`'s memory-mapped `connection_data.bin`).
     */
    fun setTransitionMatrixProvider(provider: (() -> MorphologicalTransitionMatrix?)?) {
        externalMatrixProvider = provider
    }

    internal fun setForceUnavailableForTesting(unavailable: Boolean) {
        forceUnavailableForTesting = unavailable
    }

    /**
     * Preloads the surface lexicon and resolves the transition matrix off the UI thread.
     */
    fun warmUp(): Boolean {
        if (forceUnavailableForTesting) return false
        val lexOk = ensureLexiconLoaded() != null
        val matOk = resolveTransitionMatrix() != null
        return lexOk && matOk
    }

    /**
     * Returns true if both the compact surface lexicon and the Mozc transition matrix are ready.
     */
    fun isReady(): Boolean {
        if (forceUnavailableForTesting) return false
        return ensureLexiconLoaded() != null && resolveTransitionMatrix() != null
    }

    fun getLexiconSize(): Int = ensureLexiconLoaded()?.entries?.size ?: 0

    fun getRoleForPosId(posId: Int): MorphPosRole {
        val table = ensureLexiconLoaded()?.posRoleTable ?: return MorphPosRole.OTHER
        return if (posId in table.indices) table[posId] else MorphPosRole.OTHER
    }

    /**
     * Tokenizes [text] into a minimum-cost sequence of Mozc morphemes using Viterbi decoding.
     * Returns `null` if either the surface lexicon or transition matrix is unavailable.
     */
    fun tokenize(text: String): List<MorphToken>? {
        if (forceUnavailableForTesting) return null
        val lex = ensureLexiconLoaded() ?: return null
        val matrix = resolveTransitionMatrix() ?: return null
        if (text.isEmpty()) return emptyList()

        val n = text.length
        val lattice = Array<ArrayList<LatticeNode>?>(n + 1) { null }
        val bosList = ArrayList<LatticeNode>(1)
        bosList.add(LatticeNode(-1, 0, "", POS_BOS_EOS, POS_BOS_EOS, 0, null))
        lattice[0] = bosList

        val maxLen = lex.maxSurfaceLength

        for (i in 0 until n) {
            val prevNodes = lattice[i] ?: continue
            var matchedAny = false
            val maxEnd = minOf(n, i + maxLen)

            for (j in (i + 1)..maxEnd) {
                val sub = text.substring(i, j)
                val packedEntries = lex.entries[sub] ?: continue
                matchedAny = true
                var destList = lattice[j]
                if (destList == null) {
                    destList = ArrayList(4)
                    lattice[j] = destList
                }
                for (packed in packedEntries) {
                    val lid = ((packed ushr 32) and 0xFFFFL).toInt()
                    val rid = ((packed ushr 16) and 0xFFFFL).toInt()
                    val wcost = packed.toShort().toInt()
                    var bestTotal = Int.MAX_VALUE
                    var bestPrev: LatticeNode? = null
                    for (pIdx in prevNodes.indices) {
                        val prev = prevNodes[pIdx]
                        val tc = matrix.getTransitionCost(prev.rid, lid)
                        val tot = prev.totalCost + tc + wcost
                        if (tot < bestTotal) {
                            bestTotal = tot
                            bestPrev = prev
                        }
                    }
                    if (bestPrev != null) {
                        destList.add(LatticeNode(i, j, sub, lid, rid, bestTotal, bestPrev))
                    }
                }
            }

            // Unknown-word handling matching Mozc/MeCab OOV spans
            val ch = text[i]
            var unkAdded = false
            when {
                isKanji(ch) -> {
                    var k = i
                    while (k < n && (k - i) < 8 && isKanji(text[k])) {
                        k++
                        val sub = text.substring(i, k)
                        addUnknownNode(lattice, prevNodes, matrix, i, k, sub, POS_NOUN_GENERAL, 7000 + (k - i) * 250)
                        unkAdded = true
                    }
                }
                isKatakana(ch) -> {
                    var k = i + 1
                    while (k < n && isKatakana(text[k])) k++
                    val sub = text.substring(i, k)
                    addUnknownNode(lattice, prevNodes, matrix, i, k, sub, POS_NOUN_GENERAL, 6000)
                    unkAdded = true
                }
                isAlnum(ch) -> {
                    var k = i + 1
                    while (k < n && isAlnum(text[k])) k++
                    val sub = text.substring(i, k)
                    addUnknownNode(lattice, prevNodes, matrix, i, k, sub, POS_NOUN_GENERAL, 6000)
                    unkAdded = true
                }
            }

            if (!matchedAny || !unkAdded) {
                val singlePid = unknownCharPosId(ch)
                val sub = text.substring(i, i + 1)
                addUnknownNode(lattice, prevNodes, matrix, i, i + 1, sub, singlePid, 10500)
            }
        }

        val endNodes = lattice[n] ?: return null
        var bestTotal = Int.MAX_VALUE
        var bestEnd: LatticeNode? = null
        for (pIdx in endNodes.indices) {
            val prev = endNodes[pIdx]
            val tc = matrix.getTransitionCost(prev.rid, POS_BOS_EOS)
            val tot = prev.totalCost + tc
            if (tot < bestTotal) {
                bestTotal = tot
                bestEnd = prev
            }
        }
        if (bestEnd == null) return null

        val reversed = ArrayList<MorphToken>(n / 2 + 2)
        val roleTable = lex.posRoleTable
        var cur: LatticeNode? = bestEnd
        while (cur != null && cur.start >= 0) {
            val lRole = if (cur.lid in roleTable.indices) roleTable[cur.lid] else MorphPosRole.OTHER
            val rRole = if (cur.rid in roleTable.indices) roleTable[cur.rid] else MorphPosRole.OTHER
            reversed.add(MorphToken(cur.start, cur.end, cur.surface, cur.lid, cur.rid, lRole, rRole))
            cur = cur.prev
        }
        reversed.reverse()
        return reversed
    }

    private fun addUnknownNode(
        lattice: Array<ArrayList<LatticeNode>?>,
        prevNodes: ArrayList<LatticeNode>,
        matrix: MorphologicalTransitionMatrix,
        start: Int,
        end: Int,
        surface: String,
        posId: Int,
        wordCost: Int
    ) {
        var bestTotal = Int.MAX_VALUE
        var bestPrev: LatticeNode? = null
        for (pIdx in prevNodes.indices) {
            val prev = prevNodes[pIdx]
            val tc = matrix.getTransitionCost(prev.rid, posId)
            val tot = prev.totalCost + tc + wordCost
            if (tot < bestTotal) {
                bestTotal = tot
                bestPrev = prev
            }
        }
        if (bestPrev != null) {
            var destList = lattice[end]
            if (destList == null) {
                destList = ArrayList(2)
                lattice[end] = destList
            }
            destList.add(LatticeNode(start, end, surface, posId, posId, bestTotal, bestPrev))
        }
    }

    private fun isKanji(c: Char): Boolean =
        c in '\u4E00'..'\u9FFF' || c in '\u3400'..'\u4DBF' || c == '々'

    private fun isKatakana(c: Char): Boolean =
        c in '\u30A0'..'\u30FF' || c == 'ー'

    private fun isAlnum(c: Char): Boolean =
        c in '0'..'9' || c in 'a'..'z' || c in 'A'..'Z' ||
            c in '０'..'９' || c in 'ａ'..'ｚ' || c in 'Ａ'..'Ｚ'

    private fun unknownCharPosId(c: Char): Int = when (c) {
        '。', '！', '？', '\n', '.', '!', '?' -> POS_SYMBOL_PERIOD
        '、', '，', ',' -> POS_SYMBOL_COMMA
        '」', '』', '）', '】', ')' -> POS_SYMBOL_CLOSE_BRACKET
        '「', '『', '（', '【', '(' -> POS_SYMBOL_OPEN_BRACKET
        '…', '〜', '～', '・', ' ', '　' -> POS_SYMBOL_GENERAL
        else -> POS_NOUN_GENERAL
    }

    private fun ensureLexiconLoaded(): LexiconSnapshot? {
        lexiconSnapshot?.let { return it }
        if (lexiconLoadAttempted) return null
        synchronized(lexiconLock) {
            lexiconSnapshot?.let { return it }
            if (lexiconLoadAttempted) return null
            lexiconLoadAttempted = true
            lexiconSnapshot = loadLexiconFromResources()
            return lexiconSnapshot
        }
    }

    private fun openResource(path: String): InputStream? {
        return JapaneseMorphologicalAnalyzer::class.java.classLoader?.getResourceAsStream(path)
            ?: Thread.currentThread().contextClassLoader?.getResourceAsStream(path)
    }

    private fun loadLexiconFromResources(): LexiconSnapshot? {
        val stream = openResource(LEXICON_RESOURCE_PATH) ?: return null
        return try {
            DataInputStream(BufferedInputStream(stream, 65536)).use { dis ->
                val magic = readIntLE(dis)
                val version = readUnsignedShortLE(dis)
                val posTableSize = readUnsignedShortLE(dis)
                if (magic != MAGIC_JMOR || version != EXPECTED_VERSION || posTableSize <= 0) {
                    return null
                }

                val roles = MorphPosRole.values()
                val roleBytes = ByteArray(posTableSize)
                dis.readFully(roleBytes)
                val posRoleTable = Array(posTableSize) { idx ->
                    val ord = roleBytes[idx].toInt() and 0xFF
                    if (ord in roles.indices) roles[ord] else MorphPosRole.OTHER
                }

                val surfaceCount = readIntLE(dis)
                val maxSurfaceLength = readUnsignedShortLE(dis)
                val map = HashMap<String, LongArray>((surfaceCount * 4) / 3 + 16)

                val strBuf = ByteArray(256)
                for (sIdx in 0 until surfaceCount) {
                    val utf8Len = dis.readUnsignedByte()
                    val entryCount = dis.readUnsignedByte()
                    dis.readFully(strBuf, 0, utf8Len)
                    val surface = String(strBuf, 0, utf8Len, StandardCharsets.UTF_8)
                    val entries = LongArray(entryCount)
                    for (eIdx in 0 until entryCount) {
                        val lid = readUnsignedShortLE(dis).toLong()
                        val rid = readUnsignedShortLE(dis).toLong()
                        val cost = readShortLE(dis).toLong() and 0xFFFFL
                        entries[eIdx] = (lid shl 32) or (rid shl 16) or cost
                    }
                    map[surface] = entries
                }

                LexiconSnapshot(
                    posRoleTable = posRoleTable,
                    entries = map,
                    maxSurfaceLength = maxSurfaceLength.coerceAtLeast(1)
                )
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun resolveTransitionMatrix(): MorphologicalTransitionMatrix? {
        externalMatrixProvider?.invoke()?.let { return it }
        fallbackMmapMatrix?.let { return it }
        if (fallbackMatrixAttempted) return null
        synchronized(matrixLock) {
            externalMatrixProvider?.invoke()?.let { return it }
            fallbackMmapMatrix?.let { return it }
            if (fallbackMatrixAttempted) return null
            fallbackMatrixAttempted = true
            fallbackMmapMatrix = discoverAndMapConnectionMatrix()
            return fallbackMmapMatrix
        }
    }

    private fun discoverAndMapConnectionMatrix(): MorphologicalTransitionMatrix? {
        val candidates = listOf(
            File("app/src/main/assets/mozc/connection_data.bin"),
            File("src/main/assets/mozc/connection_data.bin"),
            File("../app/src/main/assets/mozc/connection_data.bin"),
            File("tools/mozc_dict/connection_data.bin"),
            File("../tools/mozc_dict/connection_data.bin")
        )
        val file = candidates.firstOrNull { it.isFile && it.length() >= 6L } ?: return null
        return try {
            val raf = RandomAccessFile(file, "r")
            val channel = raf.channel
            val header = ByteBuffer.allocate(6).order(ByteOrder.LITTLE_ENDIAN)
            if (channel.read(header) < 6) {
                channel.close()
                raf.close()
                return null
            }
            header.flip()
            val magic = header.int
            val size = header.short.toInt() and 0xFFFF
            if (magic != MAGIC_MOZC || size <= 0) {
                channel.close()
                raf.close()
                return null
            }
            val expectedBytes = size.toLong() * size.toLong() * 2L
            if (file.length() < 6L + expectedBytes) {
                channel.close()
                raf.close()
                return null
            }
            val mapped = channel.map(FileChannel.MapMode.READ_ONLY, 6L, expectedBytes)
            mapped.order(ByteOrder.LITTLE_ENDIAN)
            MmapTransitionMatrix(size, mapped.asShortBuffer(), channel, raf)
        } catch (_: Exception) {
            null
        }
    }

    private fun readIntLE(dis: DataInputStream): Int {
        val b0 = dis.readUnsignedByte()
        val b1 = dis.readUnsignedByte()
        val b2 = dis.readUnsignedByte()
        val b3 = dis.readUnsignedByte()
        return b0 or (b1 shl 8) or (b2 shl 16) or (b3 shl 24)
    }

    private fun readUnsignedShortLE(dis: DataInputStream): Int {
        val b0 = dis.readUnsignedByte()
        val b1 = dis.readUnsignedByte()
        return b0 or (b1 shl 8)
    }

    private fun readShortLE(dis: DataInputStream): Short {
        return readUnsignedShortLE(dis).toShort()
    }
}
