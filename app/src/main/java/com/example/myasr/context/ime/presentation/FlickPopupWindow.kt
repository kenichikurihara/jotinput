package com.example.myasr.context.ime.presentation

import com.example.myasr.context.kanakanji.domain.JapaneseKanaUtils

import android.content.Context
import android.util.Log
import android.view.Gravity
import android.view.View
import android.widget.PopupWindow

/**
 * Manages the floating [PopupWindow] that renders the 5-petal flick preview or single-key callout
 * above a pressed key, allowing top-row keys ("あ", "か", "さ", "1..0", "q..p") to extend above
 * the IME window without modifying the IME window's height or insets.
 */
class FlickPopupWindow(context: Context) {

    private val TAG = "FlickPopupWindow"

    val contentView = FlickPopupContentView(context)

    private val popupWindow = PopupWindow(contentView).apply {
        isTouchable = false
        isFocusable = false
        isClippingEnabled = false
        setBackgroundDrawable(null)
        animationStyle = 0
    }

    var hasFailed: Boolean = false
        private set

    val isShowing: Boolean
        get() = popupWindow.isShowing

    /**
     * Shows or updates the popup window for the given key.
     * Returns true if the popup window was successfully shown, false if fallback should be used.
     */
    fun show(
        anchor: View,
        keyCenterXInView: Float,
        keyCenterYInView: Float,
        rowHeight: Float,
        kanaIndex: Int,
        mode: JapaneseKanaUtils.KeyboardMode,
        direction: JapaneseKanaUtils.FlickDirection,
        singleLabel: String? = null
    ): Boolean {
        if (!anchor.isAttachedToWindow || anchor.windowToken == null) {
            return false
        }

        return try {
            val winLoc = IntArray(2)
            val scrLoc = IntArray(2)
            anchor.getLocationInWindow(winLoc)
            anchor.getLocationOnScreen(scrLoc)

            val anchorKeyX = winLoc[0] + keyCenterXInView
            val anchorKeyY = winLoc[1] + keyCenterYInView
            val density = anchor.resources.displayMetrics.density
            val containerWidth = anchor.resources.displayMetrics.widthPixels

            val spec = FlickPopupGeometry.compute(
                keyCenterX = anchorKeyX,
                keyCenterY = anchorKeyY,
                rowHeight = rowHeight,
                density = density,
                containerWidthPx = containerWidth
            )

            contentView.bind(spec, kanaIndex, mode, direction, singleLabel)

            popupWindow.width = spec.popupSizePx
            popupWindow.height = spec.popupSizePx
            if (popupWindow.isShowing) {
                popupWindow.update(spec.popupX, spec.popupY, spec.popupSizePx, spec.popupSizePx)
            } else {
                popupWindow.showAtLocation(anchor, Gravity.NO_GRAVITY, spec.popupX, spec.popupY)
            }
            true
        } catch (e: Exception) {
            Log.w(TAG, "PopupWindow show failed, falling back to in-view popup: ${e.message}")
            false
        }
    }

    fun updateThemeColors(isNight: Boolean) {
        contentView.updateThemeColors(isNight)
    }

    fun showOptionStrip(
        anchor: View,
        keyCenterXInView: Float,
        keyCenterYInView: Float,
        rowHeight: Float,
        options: List<String>,
        selectedIndex: Int
    ): FlickPopupGeometry.OptionStripSpec? {
        if (options.isEmpty() || !anchor.isAttachedToWindow || anchor.windowToken == null) {
            return null
        }

        return try {
            val winLoc = IntArray(2)
            anchor.getLocationInWindow(winLoc)

            val anchorKeyX = winLoc[0] + keyCenterXInView
            val anchorKeyY = winLoc[1] + keyCenterYInView
            val density = anchor.resources.displayMetrics.density
            val containerWidth = anchor.rootView?.width?.takeIf { it > 0 }
                ?: anchor.resources.displayMetrics.widthPixels

            val spec = FlickPopupGeometry.computeOptionStrip(
                options = options,
                keyCenterX = anchorKeyX,
                keyCenterY = anchorKeyY,
                rowHeight = rowHeight,
                density = density,
                containerWidthPx = containerWidth
            )
            if (spec.cells.isEmpty()) return null

            contentView.bindOptionStrip(spec, selectedIndex)

            popupWindow.width = spec.popupWidthPx
            popupWindow.height = spec.popupHeightPx
            if (popupWindow.isShowing) {
                popupWindow.update(spec.popupX, spec.popupY, spec.popupWidthPx, spec.popupHeightPx)
            } else {
                popupWindow.showAtLocation(anchor, Gravity.NO_GRAVITY, spec.popupX, spec.popupY)
            }
            spec
        } catch (e: Exception) {
            Log.w(TAG, "PopupWindow showOptionStrip failed, falling back to in-view popup: ${e.message}")
            null
        }
    }

    fun updateOptionStripSelection(selectedIndex: Int) {
        contentView.setSelectedOptionIndex(selectedIndex)
    }

    fun updateDirection(direction: JapaneseKanaUtils.FlickDirection) {
        contentView.setDirection(direction)
    }

    fun updateSingleLabel(label: String) {
        contentView.setSingleLabel(label)
    }

    fun dismiss() {
        try {
            if (popupWindow.isShowing) {
                popupWindow.dismiss()
            }
        } catch (e: Exception) {
            Log.w(TAG, "PopupWindow dismiss error: ${e.message}")
        }
    }
}
