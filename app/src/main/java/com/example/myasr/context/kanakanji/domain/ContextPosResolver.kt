package com.example.myasr.context.kanakanji.domain

/**
 * Pure domain resolver for Mozc surface POS indices, canonical grammatical particle RIDs,
 * and ConnectionMatrix-backed dynamic multi-bunsetsu tail validation.
 *
 * Ensures canonical grammatical particles (e.g. `の -> 433` adnominal vs `374` case-marking)
 * take precedence over arbitrary first-seen TSV entries, and stores the lowest-cost POS/reading
 * per surface to avoid poisoning context transitions with rare homographs.
 */
object ContextPosResolver {

    val CANONICAL_PARTICLE_RID_MAP: Map<String, Int> = mapOf(
        "は" to 283,
        "が" to 369,
        "を" to 379,
        "に" to 372,
        "で" to 370,
        "と" to 371,
        "の" to 433,
        "も" to 284,
        "か" to 325,
        "から" to 368,
        "まで" to 314,
        "です" to 172,
        "ます" to 240,
        "でした" to 172,
        "ました" to 240,
        "た" to 142,
        "だ" to 165,
        "て" to 348
    )

    const val MAX_VERB_TAIL_TRANSITION_COST = 1800

    /**
     * Returns `(tailLid, maxAllowedTransitionCost)` for validating dynamic multi-bunsetsu tails
     * against the Mozc [ConnectionMatrix], or `null` if the tail has no registered constraint.
     */
    fun tailValidationSpec(tailSurface: String): Pair<Int, Int>? = when (tailSurface) {
        "ています", "ているのに", "ております", "てください" ->
            MozcPosCatalog.POS_PARTICLE_TE to MAX_VERB_TAIL_TRANSITION_COST
        "ます", "ました" ->
            MozcPosCatalog.POS_AUX_MASU to MAX_VERB_TAIL_TRANSITION_COST
        "です", "でした", "ですので", "ですが", "でしょうか" ->
            MozcPosCatalog.POS_AUX_DESU to (ConnectionMatrix.INVALID_COST - 1)
        "中", "中ですので" ->
            MozcPosCatalog.POS_SUFFIX_CHUU to (ConnectionMatrix.INVALID_COST - 1)
        "します", "しました", "しています", "いたします" ->
            MozcPosCatalog.POS_SAHEN_SURU_MASU to (ConnectionMatrix.INVALID_COST - 1)
        else -> null
    }

    /**
     * Lowest-cost surface-to-POS/reading index used for context boundary RID lookup,
     * leading LID prediction transitions, and greedy reading inference.
     */
    class SurfacePosIndex {
        private val surfaceToRidMap = HashMap<String, Int>(16384)
        private val surfaceToRidCostMap = HashMap<String, Int>(16384)
        private val surfaceToLidMap = HashMap<String, Int>(16384)
        private val surfaceToLidCostMap = HashMap<String, Int>(16384)
        private val surfaceToReadingMap = HashMap<String, String>(16384)
        private val surfaceToReadingCostMap = HashMap<String, Int>(16384)

        fun clear() {
            surfaceToRidMap.clear()
            surfaceToRidCostMap.clear()
            surfaceToLidMap.clear()
            surfaceToLidCostMap.clear()
            surfaceToReadingMap.clear()
            surfaceToReadingCostMap.clear()
        }

        fun record(reading: String, surface: String, cost: Int, lid: Int, rid: Int) {
            if (rid > 0) {
                val prevCost = surfaceToRidCostMap[surface]
                if (prevCost == null || cost < prevCost) {
                    surfaceToRidMap[surface] = rid
                    surfaceToRidCostMap[surface] = cost
                }
            }
            if (lid > 0) {
                val prevCost = surfaceToLidCostMap[surface]
                if (prevCost == null || cost < prevCost) {
                    surfaceToLidMap[surface] = lid
                    surfaceToLidCostMap[surface] = cost
                }
            }
            if (reading.isNotEmpty()) {
                val prevCost = surfaceToReadingCostMap[surface]
                if (prevCost == null || cost < prevCost) {
                    surfaceToReadingMap[surface] = reading
                    surfaceToReadingCostMap[surface] = cost
                }
            }
        }

        fun resolveContextRid(contextKey: String): Int {
            if (contextKey.isEmpty()) return 0
            CANONICAL_PARTICLE_RID_MAP[contextKey]?.let { return it }
            surfaceToRidMap[contextKey]?.takeIf { it > 0 }?.let { return it }
            val last = contextKey.last()
            if (last in '0'..'9' || last in '０'..'９') {
                return MozcPosCatalog.POS_NUMERAL
            }
            return 0
        }

        fun lookupSurfaceRid(surface: String): Int {
            if (surface.isEmpty()) return 0
            val trailing = JapaneseKanaUtils.extractLastWordOrParticle(surface)
            CANONICAL_PARTICLE_RID_MAP[trailing]?.let { return it }
            surfaceToRidMap[surface]?.let { if (it > 0) return it }
            for (len in minOf(surface.length - 1, 6) downTo 1) {
                val suffix = surface.substring(surface.length - len)
                surfaceToRidMap[suffix]?.let { if (it > 0) return it }
            }
            return 0
        }

        fun lookupLeadingLid(surface: String): Int {
            surfaceToLidMap[surface]?.let { if (it > 0) return it }
            for (len in minOf(surface.length - 1, 6) downTo 1) {
                val prefix = surface.substring(0, len)
                surfaceToLidMap[prefix]?.let { if (it > 0) return it }
            }
            return 0
        }

        fun exactSurfaceReading(surface: String): String? = surfaceToReadingMap[surface]

        /**
         * Infers the Hiragana reading for an SLM-generated surface string using exact lexicon lookup
         * with greedy longest-prefix morphological decomposition fallback.
         */
        fun inferReading(surface: String): String {
            if (surface.isEmpty()) return ""
            surfaceToReadingMap[surface]?.let { return it }
            if (JapaneseKanaUtils.isAllHiragana(surface)) return surface

            val sb = StringBuilder()
            var i = 0
            val n = surface.length
            while (i < n) {
                var matched = false
                val maxLen = minOf(n - i, 8)
                for (len in maxLen downTo 1) {
                    val sub = surface.substring(i, i + len)
                    val subReading = surfaceToReadingMap[sub]
                    if (subReading != null) {
                        sb.append(subReading)
                        i += len
                        matched = true
                        break
                    }
                }
                if (!matched) {
                    val ch = surface[i].toString()
                    sb.append(JapaneseKanaUtils.normalizeReading(ch))
                    i++
                }
            }
            return sb.toString()
        }
    }
}
