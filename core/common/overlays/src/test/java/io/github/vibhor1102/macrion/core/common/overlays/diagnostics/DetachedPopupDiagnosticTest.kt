/* SPDX-License-Identifier: GPL-3.0-or-later */
package io.github.vibhor1102.macrion.core.common.overlays.diagnostics

import io.github.vibhor1102.macrion.core.common.overlays.dialog.implementation.navbar.disposeTabCompositionsOnDetach
import android.content.ContextWrapper
import android.os.IBinder
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.FrameLayout
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.ViewCompositionStrategy
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Popup
import org.junit.Assert.*
import io.github.vibhor1102.macrion.core.common.overlays.ComposeFrameRule
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode

/** Diagnostic reproduction of the editor's AndroidView-hosted, retained tab composition. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class)
@LooperMode(LooperMode.Mode.PAUSED)
class DetachedPopupDiagnosticTest {
    @get:Rule val frames = ComposeFrameRule()

    @Test fun disposingDetachedTabPreventsPopupRequestAndAllowsReopening() {
        checkDetachedPopup(true)
        checkDetachedPopup(false)
    }

    private fun checkDetachedPopup(retainComposition: Boolean) {
        val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        val activity = controller.get()
        val expanded = mutableStateOf(false)
        val popupTokens = mutableListOf<IBinder?>()
        val realManager = activity.getSystemService(WindowManager::class.java)
        val recordingManager = object : WindowManager by realManager {
            override fun addView(view: View, params: ViewGroup.LayoutParams) {
                popupTokens.add((params as WindowManager.LayoutParams).token)
                // Capture the request without asking Robolectric's window server to validate it.
            }
            override fun updateViewLayout(view: View, params: ViewGroup.LayoutParams) = Unit
            override fun removeViewImmediate(view: View) = Unit
        }
        val context = object : ContextWrapper(activity) {
            override fun getSystemService(name: String): Any? =
                if (name == WINDOW_SERVICE) recordingManager else super.getSystemService(name)
        }
        val child = ComposeView(context).apply {
            setViewCompositionStrategy(ViewCompositionStrategy.DisposeOnViewTreeLifecycleDestroyed)
            setContent { if (expanded.value) Popup { Box {} } }
        }
        val container = FrameLayout(activity).apply { addView(child) }
        if (!retainComposition) container.disposeTabCompositionsOnDetach()
        val host = ComposeView(activity).apply {
            setParentCompositionContext(frames.recomposer)
            setContent { AndroidView(factory = { container }) }
        }
        activity.setContentView(host)
        controller.visible()
        frames.pumpFrames()
        assertTrue(child.isAttachedToWindow)
        assertTrue(child.hasComposition)
        assertNotNull(child.applicationWindowToken)
        // Queue opening a popup, then switch tabs before Compose applies that state change.
        expanded.value = true
        container.removeView(child)
        assertNull(child.applicationWindowToken)
        frames.pumpFrames()
        if (retainComposition) {
            assertTrue("Retained tab should still own its composition", child.hasComposition)
            assertEquals("Detached tab attempted to open a popup", 1, popupTokens.size)
            assertNull("Popup has no valid parent window token", popupTokens.single())
        } else {
            assertFalse(child.hasComposition)
            assertTrue(popupTokens.isEmpty())
        }
        if (!retainComposition) {
            expanded.value = false
            container.addView(child)
            child.measure(View.MeasureSpec.makeMeasureSpec(200, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(200, View.MeasureSpec.EXACTLY))
            child.layout(0, 0, 200, 200)
            child.viewTreeObserver.dispatchOnPreDraw()
            frames.pumpFrames()
            assertTrue("Tab composition is recreated on return", child.hasComposition)
            expanded.value = true
            frames.pumpFrames()
            assertEquals(1, popupTokens.size)
            assertNotNull("Reopened popup uses the attached window", popupTokens.single())
        }
        child.disposeComposition()
        controller.pause().stop().destroy()
    }
}
