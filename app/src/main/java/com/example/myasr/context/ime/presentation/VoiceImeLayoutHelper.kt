package com.example.myasr.context.ime.presentation

import android.content.Context
import android.view.View
import android.view.ViewGroup

/**
 * Stateless layout dimension helper extracted from VoiceInputMethodService to keep the IME
 * entrypoint focused on InputMethodService lifecycle and orchestration.
 */
object VoiceImeLayoutHelper {
    fun applyKeyboardDimensions(
        context: Context,
        keyboardRoot: View?,
        keyboardHeader: View?,
        contextBarContainer: View?
    ) {
        val root = keyboardRoot ?: return
        val targetHeight = KeyboardHeightManager.calculateKeyboardHeightPx(context)
        val targetHeaderHeight = KeyboardHeightManager.calculateHeaderHeightPx(context)
        val contextBarHeight = KeyboardHeightManager.calculateContextBarHeightPx(context)

        val totalHeight = targetHeight + contextBarHeight
        val hadLayoutParams = root.layoutParams != null
        val rootParams = root.layoutParams ?: ViewGroup.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            totalHeight
        )
        if (!hadLayoutParams || rootParams.height != totalHeight) {
            rootParams.height = totalHeight
            root.layoutParams = rootParams
        }

        if (keyboardHeader != null &&
            keyboardHeader.layoutParams != null &&
            keyboardHeader.layoutParams.height != targetHeaderHeight
        ) {
            val headerParams = keyboardHeader.layoutParams
            headerParams.height = targetHeaderHeight
            keyboardHeader.layoutParams = headerParams
        }

        if (contextBarContainer != null &&
            contextBarContainer.layoutParams != null &&
            contextBarHeight > 0 &&
            contextBarContainer.layoutParams.height != contextBarHeight
        ) {
            val barParams = contextBarContainer.layoutParams
            barParams.height = contextBarHeight
            contextBarContainer.layoutParams = barParams
        }
    }
}
