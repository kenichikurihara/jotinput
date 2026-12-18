package com.example.myasr.context.ime.presentation

import com.example.myasr.context.kanakanji.domain.JapaneseKanaUtils

import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.roundToInt

/**
 * Pure-Kotlin geometry calculator for the 5-petal Japanese flick popup preview
 * and multi-option QWERTY/symbol long-press strip/grid.
 * Free of Android framework dependencies so it can be unit-tested directly on the JVM.
 */
object FlickPopupGeometry {

    data class OptionCell(
        val index: Int,
        val label: String,
        val row: Int,
        val col: Int,
        val left: Float,
        val top: Float,
        val right: Float,
        val bottom: Float
    ) {
        val centerX: Float get() = (left + right) * 0.5f
        val centerY: Float get() = (top + bottom) * 0.5f
    }

    data class OptionStripSpec(
        val popupWidthPx: Int,
        val popupHeightPx: Int,
        val popupX: Int,
        val popupY: Int,
        val rows: Int,
        val cols: Int,
        val cellWidthPx: Float,
        val cellHeightPx: Float,
        val padXPx: Float,
        val padYPx: Float,
        val shadowPadPx: Float,
        val cardLeft: Float,
        val cardTop: Float,
        val cardRight: Float,
        val cardBottom: Float,
        val textSizePx: Float,
        val cells: List<OptionCell>
    )

    data class PetalPoint(
        val direction: JapaneseKanaUtils.FlickDirection,
        val x: Float,
        val y: Float
    )

    data class Spec(
        val popupSizePx: Int,
        val petalRadius: Float,
        val distance: Float,
        val textSizePx: Float,
        val localCenterX: Float,
        val localCenterY: Float,
        val popupX: Int,
        val popupY: Int,
        val petals: List<PetalPoint>
    )

    data class TwelveKeyGridSpec(
        val widthPx: Float,
        val heightPx: Float,
        val rowHeight: Float,
        val sidePaddingPx: Float,
        val colWidth: Float,
        val marginX: Float,
        val marginY: Float,
        val pillMarginY: Float,
        val leftDividerX: Float,
        val rightDividerX: Float
    ) {
        val visualKeyWidth: Float
            get() = colWidth - 2f * marginX

        fun colLeft(col: Int): Float = sidePaddingPx + col * colWidth
        fun colRight(col: Int): Float = sidePaddingPx + (col + 1) * colWidth
        fun hitLeft(col: Int): Float = if (col == 0) 0f else colLeft(col)
        fun hitRight(col: Int): Float = if (col == 4) widthPx else colRight(col)
    }

    /**
     * Computes Gboard-aligned 5-column x 4-row 12-key geometry (20% equal column weights)
     * for Japanese 12-key Flick and Numpad layouts across phone, foldable, tablet, and landscape sizes.
     */
    fun computeTwelveKeyGrid(
        widthPx: Float,
        heightPx: Float,
        density: Float
    ): TwelveKeyGridSpec {
        val safeDensity = if (density > 0f) density else 1f
        val safeWidthPx = widthPx.coerceAtLeast(0f)
        val safeHeightPx = heightPx.coerceAtLeast(0f)
        val widthDp = safeWidthPx / safeDensity
        val rowHeight = safeHeightPx / 4f
        // Root keyboard container in keyboard_view.xml already provides 4dp start/end padding;
        // on sw600dp+ displays (view width >= 590dp), add 4dp per side so outer body pad matches Gboard (~8dp).
        val sidePaddingPx = if (widthDp >= 590f) 4.0f * safeDensity else 0f
        val innerWidth = (safeWidthPx - sidePaddingPx * 2f).coerceAtLeast(5f)
        val colWidth = innerWidth / 5f

        val marginXDp = when {
            widthDp < 370f -> 4.2f
            widthDp < 830f -> 4.8f
            else -> 5.5f
        }
        val marginX = (marginXDp * safeDensity).coerceAtMost(colWidth * 0.10f)
        val marginY = (4.2f * safeDensity).coerceAtMost(rowHeight * 0.11f)
        val pillMarginY = (marginY + 1.5f * safeDensity).coerceAtMost(rowHeight * 0.14f)
        val leftDividerX = sidePaddingPx + colWidth
        val rightDividerX = safeWidthPx - sidePaddingPx - colWidth

        return TwelveKeyGridSpec(
            widthPx = safeWidthPx,
            heightPx = safeHeightPx,
            rowHeight = rowHeight,
            sidePaddingPx = sidePaddingPx,
            colWidth = colWidth,
            marginX = marginX,
            marginY = marginY,
            pillMarginY = pillMarginY,
            leftDividerX = leftDividerX,
            rightDividerX = rightDividerX
        )
    }

    data class TwelveKeyTypographySpec(
        val mainTextSizePx: Float,
        val fnTextSizePx: Float,
        val actionTextSizePx: Float,
        val centerSubTextSizePx: Float,
        val popupTextSizePx: Float,
        val iconSizePx: Float,
        val iconStrokeWidthPx: Float
    )

    /**
     * Computes density-scaled typography and Material vector icon dimensions for 12-key Flick
     * and Numpad layouts so keytop glyphs and icons scale consistently with Gboard across DPIs.
     */
    fun computeTwelveKeyTypography(
        grid: TwelveKeyGridSpec,
        density: Float
    ): TwelveKeyTypographySpec {
        val safeDensity = if (density > 0f) density else 1f
        val keyHeight = (grid.rowHeight - 2f * grid.marginY).coerceAtLeast(1f)
        val iconSizePx = minOf(keyHeight * 0.50f, grid.visualKeyWidth * 0.56f)
            .coerceIn(17f * safeDensity, 27f * safeDensity)
        val iconStrokeWidthPx = (iconSizePx * 0.095f)
            .coerceIn(1.7f * safeDensity, 2.6f * safeDensity)

        return TwelveKeyTypographySpec(
            mainTextSizePx = (keyHeight * 0.56f).coerceIn(16f * safeDensity, 31f * safeDensity),
            fnTextSizePx = (keyHeight * 0.36f).coerceIn(12f * safeDensity, 20f * safeDensity),
            actionTextSizePx = (keyHeight * 0.36f).coerceIn(13f * safeDensity, 20f * safeDensity),
            centerSubTextSizePx = (keyHeight * 0.25f).coerceIn(10f * safeDensity, 14.5f * safeDensity),
            popupTextSizePx = (keyHeight * 0.44f).coerceIn(16f * safeDensity, 26f * safeDensity),
            iconSizePx = iconSizePx,
            iconStrokeWidthPx = iconStrokeWidthPx
        )
    }

    /**
     * Computes popup dimensions, local petal coordinates, and popup window (x, y) placement.
     *
     * @param keyCenterX X coordinate of the pressed key's center in anchor space
     * @param keyCenterY Y coordinate of the pressed key's center in anchor space
     * @param rowHeight Height of the key row in pixels
     * @param density Display density (resources.displayMetrics.density)
     * @param containerWidthPx Optional width of the screen/window to horizontally clamp popupX
     */
    fun compute(
        keyCenterX: Float,
        keyCenterY: Float,
        rowHeight: Float,
        density: Float,
        containerWidthPx: Int = 0
    ): Spec {
        val petalRadius = (rowHeight * 0.34f).coerceIn(16f * density, 26f * density)
        val distance = (rowHeight * 0.52f).coerceIn(24f * density, 38f * density)
        val textSizePx = (rowHeight * 0.35f).coerceIn(20f, 38f)

        // Padding for shadow layer (blur 8px + dy 4px)
        val shadowPad = (6f * density).coerceAtLeast(12f)
        val halfExtent = distance + petalRadius + shadowPad
        val popupSizePx = ceil(halfExtent * 2f).toInt()

        val localCx = popupSizePx / 2f
        val localCy = popupSizePx / 2f

        val desiredCenterX = keyCenterX
        val desiredCenterY = keyCenterY - (rowHeight * 0.95f)

        val rawPopupX = (desiredCenterX - localCx).roundToInt()
        val popupY = (desiredCenterY - localCy).roundToInt()

        val popupX = if (containerWidthPx > popupSizePx) {
            rawPopupX.coerceIn(0, containerWidthPx - popupSizePx)
        } else {
            rawPopupX
        }

        val petals = listOf(
            PetalPoint(JapaneseKanaUtils.FlickDirection.CENTER, localCx, localCy),
            PetalPoint(JapaneseKanaUtils.FlickDirection.LEFT, localCx - distance, localCy),
            PetalPoint(JapaneseKanaUtils.FlickDirection.UP, localCx, localCy - distance),
            PetalPoint(JapaneseKanaUtils.FlickDirection.RIGHT, localCx + distance, localCy),
            PetalPoint(JapaneseKanaUtils.FlickDirection.DOWN, localCx, localCy + distance)
        )

        return Spec(
            popupSizePx = popupSizePx,
            petalRadius = petalRadius,
            distance = distance,
            textSizePx = textSizePx,
            localCenterX = localCx,
            localCenterY = localCy,
            popupX = popupX,
            popupY = popupY,
            petals = petals
        )
    }

    /**
     * Computes geometry for a Gboard-style horizontal strip / compact grid of alternate
     * symbols shown on long-press. Populates from the bottom row upward and expands
     * rightward on the left half of the keyboard or leftward on the right half so
     * `options[0]` always sits directly above the pressed key without clipping.
     */
    fun computeOptionStrip(
        options: List<String>,
        keyCenterX: Float,
        keyCenterY: Float,
        rowHeight: Float,
        density: Float,
        containerWidthPx: Int = 0
    ): OptionStripSpec {
        val safeDensity = if (density > 0f) density else 1f
        val safeRowHeight = rowHeight.coerceAtLeast(1f)
        val cellWidthPx = (safeRowHeight * 0.80f).coerceIn(36f * safeDensity, 52f * safeDensity)
        val cellHeightPx = (safeRowHeight * 0.86f).coerceIn(40f * safeDensity, 56f * safeDensity)
        val padXPx = 6f * safeDensity
        val padYPx = 6f * safeDensity
        val shadowPadPx = (6f * safeDensity).coerceAtLeast(12f)
        val textSizePx = (cellHeightPx * 0.48f).coerceIn(16f * safeDensity, 24f * safeDensity)

        if (options.isEmpty()) {
            return OptionStripSpec(
                popupWidthPx = 0,
                popupHeightPx = 0,
                popupX = 0,
                popupY = 0,
                rows = 0,
                cols = 0,
                cellWidthPx = cellWidthPx,
                cellHeightPx = cellHeightPx,
                padXPx = padXPx,
                padYPx = padYPx,
                shadowPadPx = shadowPadPx,
                cardLeft = 0f,
                cardTop = 0f,
                cardRight = 0f,
                cardBottom = 0f,
                textSizePx = textSizePx,
                cells = emptyList()
            )
        }

        val maxCols = if (containerWidthPx > 0) {
            ((containerWidthPx - 2f * (shadowPadPx + padXPx)) / cellWidthPx).toInt().coerceIn(4, 6)
        } else {
            6
        }
        val rows = if (options.size <= maxCols) 1 else ceil(options.size / maxCols.toFloat()).toInt()
        val cols = if (rows == 1) options.size else ceil(options.size / rows.toFloat()).toInt()

        val cardWidthPx = cols * cellWidthPx + 2f * padXPx
        val cardHeightPx = rows * cellHeightPx + 2f * padYPx
        val popupWidthPx = ceil(cardWidthPx + 2f * shadowPadPx).toInt()
        val popupHeightPx = ceil(cardHeightPx + 2f * shadowPadPx).toInt()

        val cardLeft = shadowPadPx
        val cardTop = shadowPadPx
        val cardRight = shadowPadPx + cardWidthPx
        val cardBottom = shadowPadPx + cardHeightPx

        val anchorRightToLeft = containerWidthPx > 0 && keyCenterX > containerWidthPx * 0.5f
        val anchoredColCenterLocalX = if (anchorRightToLeft) {
            cardLeft + padXPx + (cols - 0.5f) * cellWidthPx
        } else {
            cardLeft + padXPx + 0.5f * cellWidthPx
        }
        val rawPopupX = (keyCenterX - anchoredColCenterLocalX).roundToInt()
        val popupX = if (containerWidthPx > 0) {
            rawPopupX.coerceIn(0, (containerWidthPx - popupWidthPx).coerceAtLeast(0))
        } else {
            rawPopupX
        }
        val popupY = ((keyCenterY - safeRowHeight * 0.58f) - cardBottom).roundToInt()

        val gridLeft = cardLeft + padXPx
        val gridTop = cardTop + padYPx
        val cells = ArrayList<OptionCell>(options.size)
        var idx = 0
        for (row in (rows - 1) downTo 0) {
            val colRange: IntProgression = if (anchorRightToLeft) (cols - 1) downTo 0 else 0 until cols
            for (col in colRange) {
                if (idx >= options.size) break
                val left = gridLeft + col * cellWidthPx
                val top = gridTop + row * cellHeightPx
                cells.add(
                    OptionCell(
                        index = idx,
                        label = options[idx],
                        row = row,
                        col = col,
                        left = left,
                        top = top,
                        right = left + cellWidthPx,
                        bottom = top + cellHeightPx
                    )
                )
                idx++
            }
        }

        return OptionStripSpec(
            popupWidthPx = popupWidthPx,
            popupHeightPx = popupHeightPx,
            popupX = popupX,
            popupY = popupY,
            rows = rows,
            cols = cols,
            cellWidthPx = cellWidthPx,
            cellHeightPx = cellHeightPx,
            padXPx = padXPx,
            padYPx = padYPx,
            shadowPadPx = shadowPadPx,
            cardLeft = cardLeft,
            cardTop = cardTop,
            cardRight = cardRight,
            cardBottom = cardBottom,
            textSizePx = textSizePx,
            cells = cells
        )
    }

    /**
     * Maps a pointer coordinate (in the same window/view coordinate space as [OptionStripSpec.popupX]/[popupY])
     * to the selected option index in [spec].
     */
    fun hitTestOptionStrip(
        spec: OptionStripSpec,
        touchX: Float,
        touchY: Float
    ): Int {
        if (spec.cells.isEmpty() || spec.cols <= 0 || spec.rows <= 0) return -1
        val localX = touchX - spec.popupX
        val localY = touchY - spec.popupY
        val gridLeft = spec.cardLeft + spec.padXPx
        val gridTop = spec.cardTop + spec.padYPx

        val col = floor((localX - gridLeft) / spec.cellWidthPx).toInt().coerceIn(0, spec.cols - 1)
        val bottomRowTop = gridTop + (spec.rows - 1) * spec.cellHeightPx
        val row = if (spec.rows <= 1 || localY >= bottomRowTop) {
            spec.rows - 1
        } else {
            floor((localY - gridTop) / spec.cellHeightPx).toInt().coerceIn(0, spec.rows - 1)
        }

        val exact = spec.cells.firstOrNull { it.row == row && it.col == col }
        if (exact != null) return exact.index

        val inRow = spec.cells.filter { it.row == row }
        val pool = if (inRow.isNotEmpty()) inRow else spec.cells
        return pool.minByOrNull { abs(it.col - col) }?.index ?: 0
    }
}
