package com.example.myasr

import android.content.Context
import android.view.ContextThemeWrapper
import android.view.LayoutInflater
import android.view.View
import android.widget.FrameLayout
import com.example.myasr.context.ime.presentation.VoiceImeLayoutHelper
import com.google.android.material.bottomnavigation.BottomNavigationView
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * Tier 1 hermetic UI verification test (runs in headless/cloud VMs without ADB devices).
 * Verifies key layouts, the v2 3-tab structure, and extracted IME layout helper without
 * triggering native JNI library initialization.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class HeadlessUiVerificationTest {

    private fun themedContext(): Context {
        val base = RuntimeEnvironment.getApplication()
        return ContextThemeWrapper(base, R.style.Theme_MyASR)
    }

    @Test
    fun `activity_main inflates headlessly with 3-tab bottom navigation`() {
        val root = LayoutInflater.from(themedContext()).inflate(R.layout.activity_main, null)
        assertNotNull(root.findViewById<View>(R.id.mainToolbar))
        assertNotNull(root.findViewById<View>(R.id.layoutGlobalProvisioningBanner))

        val bottomNav = root.findViewById<BottomNavigationView>(R.id.bottomNav)
        assertNotNull("bottomNav must exist in activity_main", bottomNav)
        assertEquals("MainActivity must preserve the v2 3-tab structure", 3, bottomNav.menu.size())
    }

    @Test
    fun `VoiceImeLayoutHelper applies non-zero keyboard and header dimensions`() {
        val ctx = themedContext()
        val root = FrameLayout(ctx)
        val header = FrameLayout(ctx).apply {
            layoutParams = FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, 1)
        }
        val contextBar = FrameLayout(ctx).apply {
            layoutParams = FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, 1)
        }

        VoiceImeLayoutHelper.applyKeyboardDimensions(ctx, root, header, contextBar)

        assertNotNull(root.layoutParams)
        assertTrue("root height must be positive", root.layoutParams.height > 0)
        assertTrue("header height must be positive", header.layoutParams.height > 0)
    }
}
