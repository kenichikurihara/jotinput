package com.example.myasr

import android.content.Context
import android.content.res.XmlResourceParser
import android.view.ContextThemeWrapper
import com.example.myasr.context.ime.presentation.FlickKeyboardView
import com.example.myasr.context.ime.presentation.KeyboardHeightManager
import com.example.myasr.context.kanakanji.domain.JapaneseKanaUtils
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.xmlpull.v1.XmlPullParser

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = AsrApp::class)
class ImeMethodXmlRobolectricTest {

    companion object {
        private const val ANDROID_NS = "http://schemas.android.com/apk/res/android"
    }

    private data class ParsedSubtype(
        val label: String,
        val subtypeId: Int,
        val locale: String,
        val languageTag: String,
        val mode: String,
        val extraValue: String,
        val isAsciiCapable: Boolean,
        val isAuxiliary: Boolean,
        val overridesImplicitlyEnabledSubtype: Boolean,
        val physicalKeyboardHintLanguageTag: String?,
        val physicalKeyboardHintLayoutType: String?
    )

    private data class ParsedMethodXml(
        val settingsActivity: String?,
        val supportsSwitchingToNextInputMethod: Boolean,
        val subtypes: List<ParsedSubtype>
    )

    private fun parseMethodXml(context: Context): ParsedMethodXml {
        val parser: XmlResourceParser = context.resources.getXml(R.xml.method)
        var settingsActivity: String? = null
        var supportsSwitch = false
        val subtypes = mutableListOf<ParsedSubtype>()

        parser.use { xml ->
            var event = xml.eventType
            while (event != XmlPullParser.END_DOCUMENT) {
                if (event == XmlPullParser.START_TAG) {
                    when (xml.name) {
                        "input-method" -> {
                            settingsActivity = xml.getAttributeValue(ANDROID_NS, "settingsActivity")
                            supportsSwitch = xml.getAttributeBooleanValue(
                                ANDROID_NS,
                                "supportsSwitchingToNextInputMethod",
                                false
                            )
                        }
                        "subtype" -> {
                            val labelResId = xml.getAttributeResourceValue(ANDROID_NS, "label", 0)
                            val label = if (labelResId != 0) {
                                context.getString(labelResId)
                            } else {
                                xml.getAttributeValue(ANDROID_NS, "label").orEmpty()
                            }
                            subtypes.add(
                                ParsedSubtype(
                                    label = label,
                                    subtypeId = xml.getAttributeIntValue(ANDROID_NS, "subtypeId", 0),
                                    locale = xml.getAttributeValue(ANDROID_NS, "imeSubtypeLocale").orEmpty(),
                                    languageTag = xml.getAttributeValue(ANDROID_NS, "languageTag").orEmpty(),
                                    mode = xml.getAttributeValue(ANDROID_NS, "imeSubtypeMode").orEmpty(),
                                    extraValue = xml.getAttributeValue(ANDROID_NS, "imeSubtypeExtraValue").orEmpty(),
                                    isAsciiCapable = xml.getAttributeBooleanValue(
                                        ANDROID_NS,
                                        "isAsciiCapable",
                                        false
                                    ),
                                    isAuxiliary = xml.getAttributeBooleanValue(
                                        ANDROID_NS,
                                        "isAuxiliary",
                                        false
                                    ),
                                    overridesImplicitlyEnabledSubtype = xml.getAttributeBooleanValue(
                                        ANDROID_NS,
                                        "overridesImplicitlyEnabledSubtype",
                                        false
                                    ),
                                    physicalKeyboardHintLanguageTag = xml.getAttributeValue(
                                        ANDROID_NS,
                                        "physicalKeyboardHintLanguageTag"
                                    ),
                                    physicalKeyboardHintLayoutType = xml.getAttributeValue(
                                        ANDROID_NS,
                                        "physicalKeyboardHintLayoutType"
                                    )
                                )
                            )
                        }
                    }
                }
                event = xml.next()
            }
        }
        return ParsedMethodXml(settingsActivity, supportsSwitch, subtypes)
    }

    @Test
    fun `method xml declares Japanese keyboard and ASCII-capable English QWERTY keyboard subtypes`() {
        val context = RuntimeEnvironment.getApplication()
        val parsed = parseMethodXml(context)

        assertEquals("com.example.myasr.MainActivity", parsed.settingsActivity)
        assertTrue(parsed.supportsSwitchingToNextInputMethod)
        assertEquals(2, parsed.subtypes.size)

        val ja = parsed.subtypes.firstOrNull { it.locale == "ja_JP" }
            ?: throw AssertionError("Expected ja_JP subtype in method.xml")
        assertEquals("日本語", ja.label)
        assertEquals(0x4A4F5401, ja.subtypeId)
        assertEquals("ja-JP", ja.languageTag)
        assertEquals("keyboard", ja.mode)
        assertEquals("KeyboardLayoutSet=flick", ja.extraValue)
        assertFalse(ja.isAsciiCapable)
        assertFalse(ja.isAuxiliary)
        assertFalse(ja.overridesImplicitlyEnabledSubtype)

        val en = parsed.subtypes.firstOrNull { it.locale == "en_US" }
            ?: throw AssertionError("Expected en_US subtype in method.xml")
        assertEquals("English (QWERTY)", en.label)
        assertEquals(0x4A4F5402, en.subtypeId)
        assertEquals("en-US", en.languageTag)
        assertEquals("keyboard", en.mode)
        assertEquals("KeyboardLayoutSet=qwerty,AsciiCapable", en.extraValue)
        assertTrue(en.isAsciiCapable)
        assertFalse(en.isAuxiliary)
        assertFalse(en.overridesImplicitlyEnabledSubtype)
        assertEquals("en-US", en.physicalKeyboardHintLanguageTag)
        assertEquals("qwerty", en.physicalKeyboardHintLayoutType)

        // AOSP InputMethodSettingValuesWrapper.updateAsciiCapableEnabledImis() contract:
        // At least one non-auxiliary keyboard subtype must have isAsciiCapable=true so Gboard can be turned off.
        assertTrue(
            parsed.subtypes.any { st ->
                st.mode.equals("keyboard", ignoreCase = true) &&
                    st.isAsciiCapable &&
                    !st.isAuxiliary &&
                    !st.overridesImplicitlyEnabledSubtype
            }
        )
    }

    @Test
    fun `KeyboardHeightManager tracks whether last keyboard mode has been explicitly saved`() {
        val context = RuntimeEnvironment.getApplication()
        context.getSharedPreferences(KeyboardHeightManager.PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .clear()
            .commit()

        assertFalse(KeyboardHeightManager.hasSavedKeyboardMode(context))
        assertEquals(JapaneseKanaUtils.KeyboardMode.KANA, KeyboardHeightManager.getLastKeyboardMode(context))

        KeyboardHeightManager.setLastKeyboardMode(context, JapaneseKanaUtils.KeyboardMode.QWERTY)
        assertTrue(KeyboardHeightManager.hasSavedKeyboardMode(context))
        assertEquals(JapaneseKanaUtils.KeyboardMode.QWERTY, KeyboardHeightManager.getLastKeyboardMode(context))
    }

    @Test
    fun `FlickKeyboardView setMode supports non-persisting silent updates and syncPreferences preserves currentMode`() {
        val baseContext = RuntimeEnvironment.getApplication()
        baseContext.getSharedPreferences(KeyboardHeightManager.PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .clear()
            .commit()
        KeyboardHeightManager.setLastKeyboardMode(baseContext, JapaneseKanaUtils.KeyboardMode.KANA)

        val themed = ContextThemeWrapper(baseContext, R.style.Theme_MyASR)
        val view = FlickKeyboardView(themed)
        var listenerCalls = 0
        view.listener = object : FlickKeyboardView.OnKeyboardActionListener {
            override fun onTextChar(text: String) {}
            override fun onModifierPressed(direction: JapaneseKanaUtils.FlickDirection) {}
            override fun onDeletePressed(count: Int) {}
            override fun onSpacePressed() {}
            override fun onEnterPressed() {}
            override fun onGlobePressed() {}
            override fun onDictPressed() {}
            override fun onModeChanged(mode: JapaneseKanaUtils.KeyboardMode) {
                listenerCalls++
            }
        }

        // Silent non-persisted switch (e.g. password field)
        view.setMode(
            mode = JapaneseKanaUtils.KeyboardMode.QWERTY,
            persist = false,
            notifyListener = false
        )
        assertEquals(JapaneseKanaUtils.KeyboardMode.QWERTY, view.currentMode)
        assertEquals(0, listenerCalls)
        assertEquals(JapaneseKanaUtils.KeyboardMode.KANA, KeyboardHeightManager.getLastKeyboardMode(baseContext))

        // syncPreferences(restoreSavedMode = false) must not overwrite currentMode back to KANA
        view.syncPreferences(restoreSavedMode = false)
        assertEquals(JapaneseKanaUtils.KeyboardMode.QWERTY, view.currentMode)

        // Default setMode persists and notifies listener
        view.setMode(JapaneseKanaUtils.KeyboardMode.KANA)
        assertEquals(JapaneseKanaUtils.KeyboardMode.KANA, view.currentMode)
        assertEquals(1, listenerCalls)
        assertEquals(JapaneseKanaUtils.KeyboardMode.KANA, KeyboardHeightManager.getLastKeyboardMode(baseContext))
    }
}
