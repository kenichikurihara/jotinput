package com.example.myasr

import android.content.Context
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.RectF
import android.os.Looper
import android.os.SystemClock
import android.view.ContextThemeWrapper
import android.view.MotionEvent
import android.view.View
import com.example.myasr.context.ime.domain.QwertySymbolLayoutDecisionModel
import com.example.myasr.context.ime.presentation.FlickKeyboardView
import com.example.myasr.context.ime.presentation.FlickPopupGeometry
import com.example.myasr.context.ime.presentation.KeyboardHeightManager
import com.example.myasr.context.kanakanji.domain.JapaneseKanaUtils
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = AsrApp::class)
class FlickKeyboardSymbolsRobolectricTest {

    private lateinit var baseContext: Context

    @Before
    fun setUp() {
        baseContext = RuntimeEnvironment.getApplication()
        baseContext.getSharedPreferences(KeyboardHeightManager.PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .clear()
            .commit()
    }

    private data class KeySnapshot(
        val label: String,
        val subLabel: String,
        val typeName: String,
        val longPressOptions: List<String>,
        val rect: RectF,
        val hitRect: RectF
    )

    private fun readKeys(view: FlickKeyboardView): List<KeySnapshot> {
        val keysField = FlickKeyboardView::class.java.getDeclaredField("keys").apply { isAccessible = true }
        @Suppress("UNCHECKED_CAST")
        val raw = keysField.get(view) as List<Any>
        if (raw.isEmpty()) return emptyList()
        val cls = raw.first().javaClass
        val fLabel = cls.getDeclaredField("label").apply { isAccessible = true }
        val fSub = cls.getDeclaredField("subLabel").apply { isAccessible = true }
        val fType = cls.getDeclaredField("type").apply { isAccessible = true }
        val fOpts = cls.getDeclaredField("longPressOptions").apply { isAccessible = true }
        val fRect = cls.getDeclaredField("rect").apply { isAccessible = true }
        val fHit = cls.getDeclaredField("hitRect").apply { isAccessible = true }
        return raw.map { k ->
            @Suppress("UNCHECKED_CAST")
            KeySnapshot(
                label = fLabel.get(k) as String,
                subLabel = fSub.get(k) as String,
                typeName = (fType.get(k) as Enum<*>).name,
                longPressOptions = fOpts.get(k) as List<String>,
                rect = RectF(fRect.get(k) as RectF),
                hitRect = RectF(fHit.get(k) as RectF)
            )
        }
    }

    private fun createSizedKeyboard(
        widthPx: Int = 1080,
        heightPx: Int = 630,
        nightMode: Boolean = false
    ): Pair<FlickKeyboardView, MutableList<String>> {
        val config = Configuration(baseContext.resources.configuration).apply {
            uiMode = (uiMode and Configuration.UI_MODE_NIGHT_MASK.inv()) or
                if (nightMode) Configuration.UI_MODE_NIGHT_YES else Configuration.UI_MODE_NIGHT_NO
        }
        val themed = ContextThemeWrapper(baseContext.createConfigurationContext(config), R.style.Theme_MyASR)
        val committed = mutableListOf<String>()
        val view = FlickKeyboardView(themed).apply {
            measure(
                View.MeasureSpec.makeMeasureSpec(widthPx, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(heightPx, View.MeasureSpec.EXACTLY)
            )
            layout(0, 0, widthPx, heightPx)
        }
        return view to committed
    }

    private fun attachListener(
        view: FlickKeyboardView,
        committed: MutableList<String>,
        modeChanges: MutableList<JapaneseKanaUtils.KeyboardMode> = mutableListOf()
    ) {
        view.listener = object : FlickKeyboardView.OnKeyboardActionListener {
            override fun onTextChar(text: String) {
                committed.add(text)
            }
            override fun onModifierPressed(direction: JapaneseKanaUtils.FlickDirection) {}
            override fun onDeletePressed(count: Int) {}
            override fun onSpacePressed() {
                committed.add(" ")
            }
            override fun onEnterPressed() {}
            override fun onGlobePressed() {}
            override fun onDictPressed() {}
            override fun onModeChanged(mode: JapaneseKanaUtils.KeyboardMode) {
                modeChanges.add(mode)
            }
        }
    }

    private fun tapKey(view: FlickKeyboardView, key: KeySnapshot) {
        val cx = key.hitRect.centerX()
        val cy = key.hitRect.centerY()
        val t0 = SystemClock.uptimeMillis()
        view.dispatchTouchEvent(MotionEvent.obtain(t0, t0, MotionEvent.ACTION_DOWN, cx, cy, 0))
        view.dispatchTouchEvent(MotionEvent.obtain(t0, t0 + 30, MotionEvent.ACTION_UP, cx, cy, 0))
    }

    private fun holdAndSlideSelect(
        view: FlickKeyboardView,
        key: KeySnapshot,
        targetOptionIndex: Int
    ) {
        val cx = key.rect.centerX()
        val cy = key.rect.centerY()
        val t0 = SystemClock.uptimeMillis()
        view.dispatchTouchEvent(MotionEvent.obtain(t0, t0, MotionEvent.ACTION_DOWN, cx, cy, 0))
        Shadows.shadowOf(Looper.getMainLooper()).idleFor(350, TimeUnit.MILLISECONDS)

        if (key.longPressOptions.size >= 2) {
            val stripSpec = FlickPopupGeometry.computeOptionStrip(
                options = key.longPressOptions,
                keyCenterX = cx,
                keyCenterY = cy,
                rowHeight = key.rect.height(),
                density = view.resources.displayMetrics.density,
                containerWidthPx = view.width
            )
            val targetCell = stripSpec.cells.first { it.index == targetOptionIndex }
            val moveY = if (targetCell.row < stripSpec.rows - 1) {
                stripSpec.popupY + targetCell.centerY
            } else {
                cy
            }
            view.dispatchTouchEvent(
                MotionEvent.obtain(t0, t0 + 380, MotionEvent.ACTION_MOVE, stripSpec.popupX + targetCell.centerX, moveY, 0)
            )
            view.dispatchTouchEvent(
                MotionEvent.obtain(t0, t0 + 410, MotionEvent.ACTION_UP, stripSpec.popupX + targetCell.centerX, moveY, 0)
            )
        } else {
            view.dispatchTouchEvent(MotionEvent.obtain(t0, t0 + 400, MotionEvent.ACTION_UP, cx, cy, 0))
        }
    }

    @Test
    fun `symbol page navigation toggles Page 1 and Page 2 without OS mode change and resets on exit`() {
        val (view, committed) = createSizedKeyboard()
        val modeChanges = mutableListOf<JapaneseKanaUtils.KeyboardMode>()
        attachListener(view, committed, modeChanges)

        view.setMode(JapaneseKanaUtils.KeyboardMode.QWERTY)
        modeChanges.clear()

        // Tap ?123 to enter QWERTY_SYMBOLS Page 1
        val symBtn = readKeys(view).first { it.typeName == "MODE_SYMBOLS" }
        tapKey(view, symBtn)
        assertEquals(JapaneseKanaUtils.KeyboardMode.QWERTY_SYMBOLS, view.currentMode)
        assertEquals(QwertySymbolLayoutDecisionModel.SymbolPage.PAGE_1, view.currentSymbolPage)
        assertEquals(listOf(JapaneseKanaUtils.KeyboardMode.QWERTY_SYMBOLS), modeChanges)

        val page1Keys = readKeys(view)
        assertTrue(page1Keys.any { it.label == "$" && it.typeName == "QWERTY_CHAR" })
        assertTrue(page1Keys.any { it.label == "=\\<" && it.typeName == "SYMBOL_PAGE_TOGGLE" })
        assertTrue(page1Keys.any { it.label == "1234" && it.typeName == "MODE_NUMPAD" })

        // Tap =\< to switch to Page 2 without firing onModeChanged
        modeChanges.clear()
        val toggleToPage2 = page1Keys.first { it.typeName == "SYMBOL_PAGE_TOGGLE" }
        tapKey(view, toggleToPage2)
        assertEquals(JapaneseKanaUtils.KeyboardMode.QWERTY_SYMBOLS, view.currentMode)
        assertEquals(QwertySymbolLayoutDecisionModel.SymbolPage.PAGE_2, view.currentSymbolPage)
        assertTrue("Switching Page 1 -> Page 2 must not fire onModeChanged", modeChanges.isEmpty())

        val page2Keys = readKeys(view)
        assertTrue(page2Keys.any { it.label == "?123" && it.typeName == "SYMBOL_PAGE_TOGGLE" })
        assertTrue(page2Keys.any { it.label == "~" })
        assertTrue(page2Keys.any { it.label == "`" })
        assertTrue(page2Keys.any { it.label == "^" })
        assertTrue(page2Keys.any { it.label == "\\" })
        assertTrue(page2Keys.any { it.label == "<" })
        assertTrue(page2Keys.any { it.label == ">" })

        // Tap ?123 to switch back to Page 1
        val toggleToPage1 = page2Keys.first { it.typeName == "SYMBOL_PAGE_TOGGLE" }
        tapKey(view, toggleToPage1)
        assertEquals(QwertySymbolLayoutDecisionModel.SymbolPage.PAGE_1, view.currentSymbolPage)
        assertTrue(modeChanges.isEmpty())

        // Switch to Page 2, then exit via 1234 -> NUMBER and Page resets to PAGE_1
        tapKey(view, readKeys(view).first { it.typeName == "SYMBOL_PAGE_TOGGLE" })
        assertEquals(QwertySymbolLayoutDecisionModel.SymbolPage.PAGE_2, view.currentSymbolPage)
        tapKey(view, readKeys(view).first { it.typeName == "MODE_NUMPAD" })
        assertEquals(JapaneseKanaUtils.KeyboardMode.NUMBER, view.currentMode)
        assertEquals(QwertySymbolLayoutDecisionModel.SymbolPage.PAGE_1, view.currentSymbolPage)

        // Return to QWERTY, enter Symbols, go to Page 2, exit via ABC -> QWERTY and Page resets to PAGE_1
        tapKey(view, readKeys(view).first { it.typeName == "MODE_BACK_KANA" })
        assertEquals(JapaneseKanaUtils.KeyboardMode.QWERTY, view.currentMode)
        tapKey(view, readKeys(view).first { it.typeName == "MODE_SYMBOLS" })
        tapKey(view, readKeys(view).first { it.typeName == "SYMBOL_PAGE_TOGGLE" })
        assertEquals(QwertySymbolLayoutDecisionModel.SymbolPage.PAGE_2, view.currentSymbolPage)
        tapKey(view, readKeys(view).first { it.typeName == "MODE_BACK_KANA" })
        assertEquals(JapaneseKanaUtils.KeyboardMode.QWERTY, view.currentMode)
        assertEquals(QwertySymbolLayoutDecisionModel.SymbolPage.PAGE_1, view.currentSymbolPage)
    }

    @Test
    fun `tapping all Page 1 and Page 2 keys covers all 32 ASCII symbols`() {
        val (view, committed) = createSizedKeyboard()
        attachListener(view, committed)
        view.setMode(JapaneseKanaUtils.KeyboardMode.QWERTY)

        // Enter Page 1 and tap every QWERTY_CHAR key
        tapKey(view, readKeys(view).first { it.typeName == "MODE_SYMBOLS" })
        for (key in readKeys(view).filter { it.typeName == "QWERTY_CHAR" }) {
            tapKey(view, key)
        }

        // Toggle to Page 2 and tap every QWERTY_CHAR key
        tapKey(view, readKeys(view).first { it.typeName == "SYMBOL_PAGE_TOGGLE" })
        for (key in readKeys(view).filter { it.typeName == "QWERTY_CHAR" }) {
            tapKey(view, key)
        }

        val allAsciiSymbols = (33..126)
            .map { it.toChar() }
            .filter { !it.isLetterOrDigit() }
            .map { it.toString() }
            .toSet()
        val missing = allAsciiSymbols - committed.toSet()
        assertTrue("Missing tapped ASCII symbols across Page 1 & 2: $missing", missing.isEmpty())
    }

    @Test
    fun `long press option strip commits selected alternate symbols on Page 1, Page 2, and QWERTY`() {
        KeyboardHeightManager.setQwertySwipeTypingEnabled(baseContext, true)
        val (view, committed) = createSizedKeyboard()
        attachListener(view, committed)
        view.setMode(JapaneseKanaUtils.KeyboardMode.QWERTY)

        // 1. QWERTY 'd' long-press (even with swipe enabled!) -> default index 0 is '$', index 1 is '¥'
        val dKey = readKeys(view).first { it.label == "d" }
        assertEquals("$", dKey.subLabel)
        holdAndSlideSelect(view, dKey, targetOptionIndex = 0)
        holdAndSlideSelect(view, dKey, targetOptionIndex = 1)
        assertEquals(listOf("$", "¥"), committed)
        committed.clear()

        // 2. QWERTY '.' long-press (with number row ON and OFF) -> index 0 '?', index 1 '!'
        val periodNumOn = readKeys(view).first { it.label == "." }
        holdAndSlideSelect(view, periodNumOn, targetOptionIndex = 0)
        holdAndSlideSelect(view, periodNumOn, targetOptionIndex = 1)
        view.showNumberRowInQwerty = false
        val periodNumOff = readKeys(view).first { it.label == "." }
        holdAndSlideSelect(view, periodNumOff, targetOptionIndex = 2) // ','
        assertEquals(listOf("?", "!", ","), committed)
        committed.clear()
        view.showNumberRowInQwerty = true

        // 3. Page 1 '$' long-press -> index 0 '¢', index 2 '€'; Page 1 '1' -> index 1 '½'
        tapKey(view, readKeys(view).first { it.typeName == "MODE_SYMBOLS" })
        val p1Dollar = readKeys(view).first { it.label == "$" }
        holdAndSlideSelect(view, p1Dollar, targetOptionIndex = 0)
        holdAndSlideSelect(view, p1Dollar, targetOptionIndex = 2)
        val p1One = readKeys(view).first { it.label == "1" }
        holdAndSlideSelect(view, p1One, targetOptionIndex = 1)
        assertEquals(listOf("¢", "€", "½"), committed)
        committed.clear()

        // 4. Page 2 '^' long-press -> index 3 '→'
        tapKey(view, readKeys(view).first { it.typeName == "SYMBOL_PAGE_TOGGLE" })
        val p2Caret = readKeys(view).first { it.label == "^" }
        holdAndSlideSelect(view, p2Caret, targetOptionIndex = 3)
        assertEquals(listOf("→"), committed)
    }

    @Test
    fun `upward flick works only on QWERTY letter keys with subLabel and never misfires on symbols or period`() {
        KeyboardHeightManager.setQwertySwipeTypingEnabled(baseContext, false)
        val (view, committed) = createSizedKeyboard()
        attachListener(view, committed)
        view.setMode(JapaneseKanaUtils.KeyboardMode.QWERTY)

        val flickPx = 45f * view.resources.displayMetrics.density

        // Upward flick on QWERTY 'd' selects '$'
        val dKey = readKeys(view).first { it.label == "d" }
        val t0 = SystemClock.uptimeMillis()
        view.dispatchTouchEvent(MotionEvent.obtain(t0, t0, MotionEvent.ACTION_DOWN, dKey.rect.centerX(), dKey.rect.centerY(), 0))
        view.dispatchTouchEvent(MotionEvent.obtain(t0, t0 + 20, MotionEvent.ACTION_MOVE, dKey.rect.centerX(), dKey.rect.centerY() - flickPx, 0))
        view.dispatchTouchEvent(MotionEvent.obtain(t0, t0 + 40, MotionEvent.ACTION_UP, dKey.rect.centerX(), dKey.rect.centerY() - flickPx, 0))
        assertEquals(listOf("$"), committed)
        committed.clear()

        // Upward flick on QWERTY '.' does NOT emit '?' — commits '.'
        val periodKey = readKeys(view).first { it.label == "." }
        val t1 = SystemClock.uptimeMillis()
        view.dispatchTouchEvent(MotionEvent.obtain(t1, t1, MotionEvent.ACTION_DOWN, periodKey.rect.centerX(), periodKey.rect.centerY(), 0))
        view.dispatchTouchEvent(MotionEvent.obtain(t1, t1 + 20, MotionEvent.ACTION_MOVE, periodKey.rect.centerX(), periodKey.rect.centerY() - flickPx, 0))
        view.dispatchTouchEvent(MotionEvent.obtain(t1, t1 + 40, MotionEvent.ACTION_UP, periodKey.rect.centerX(), periodKey.rect.centerY() - flickPx, 0))
        assertEquals(listOf("."), committed)
        committed.clear()

        // Upward flick on Symbols Page 1 '$' does NOT emit '¢' — commits '$'
        tapKey(view, readKeys(view).first { it.typeName == "MODE_SYMBOLS" })
        val symDollar = readKeys(view).first { it.label == "$" }
        val t2 = SystemClock.uptimeMillis()
        view.dispatchTouchEvent(MotionEvent.obtain(t2, t2, MotionEvent.ACTION_DOWN, symDollar.rect.centerX(), symDollar.rect.centerY(), 0))
        view.dispatchTouchEvent(MotionEvent.obtain(t2, t2 + 20, MotionEvent.ACTION_MOVE, symDollar.rect.centerX(), symDollar.rect.centerY() - flickPx, 0))
        view.dispatchTouchEvent(MotionEvent.obtain(t2, t2 + 40, MotionEvent.ACTION_UP, symDollar.rect.centerX(), symDollar.rect.centerY() - flickPx, 0))
        assertEquals(listOf("$"), committed)
    }

    @Test
    fun `canvas drawing succeeds cleanly across Page 1, Page 2, active option strip, and Dark theme`() {
        for (night in listOf(false, true)) {
            val (view, committed) = createSizedKeyboard(nightMode = night)
            attachListener(view, committed)
            val bitmap = Bitmap.createBitmap(1080, 630, Bitmap.Config.ARGB_8888)
            val canvas = Canvas(bitmap)

            view.setMode(JapaneseKanaUtils.KeyboardMode.QWERTY)
            view.draw(canvas)

            tapKey(view, readKeys(view).first { it.typeName == "MODE_SYMBOLS" })
            view.draw(canvas)

            // Draw with active long-press popup strip on Page 1 '$'
            val dollar = readKeys(view).first { it.label == "$" }
            val t0 = SystemClock.uptimeMillis()
            view.dispatchTouchEvent(MotionEvent.obtain(t0, t0, MotionEvent.ACTION_DOWN, dollar.rect.centerX(), dollar.rect.centerY(), 0))
            Shadows.shadowOf(Looper.getMainLooper()).idleFor(350, TimeUnit.MILLISECONDS)
            view.draw(canvas)
            view.dispatchTouchEvent(MotionEvent.obtain(t0, t0 + 380, MotionEvent.ACTION_UP, dollar.rect.centerX(), dollar.rect.centerY(), 0))

            tapKey(view, readKeys(view).first { it.typeName == "SYMBOL_PAGE_TOGGLE" })
            view.draw(canvas)
            assertFalse(committed.isEmpty())
        }
    }
}
