/* Copyright (C) 2026 Vibhor Goel. SPDX-License-Identifier: GPL-3.0-or-later */
package io.github.vibhor1102.macrion.advanced.source

import android.app.Application
import android.view.WindowManager
import androidx.compose.runtime.AbstractApplier
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Composition
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Recomposer
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.SecureFlagPolicy
import io.github.vibhor1102.macrion.core.common.overlays.manager.OverlayManager
import kotlin.coroutines.EmptyCoroutineContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Exercise actual composition-local propagation without depending on emulator window validation. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class AdvancedEditorDialogPropertiesTest {
    @Test
    fun `Activity authoring uses an application dialog`() {
        val properties = readProperties { content -> content() }

        assertEquals(WindowManager.LayoutParams.TYPE_APPLICATION, properties.windowType)
        assertNull(properties.windowToken)
    }

    @Test
    fun `floating authoring propagates overlay type to nested dialog content`() {
        val properties = readProperties { content ->
            CompositionLocalProvider(
                LocalAdvancedEditorDialogWindowType provides OverlayManager.OVERLAY_WINDOW_TYPE,
            ) {
                NestedContent(content)
            }
        }

        assertEquals(WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY, properties.windowType)
        // Keep the accessibility service's context token and ordinary Material dialog policies.
        assertNull(properties.windowToken)
        assertTrue(properties.dismissOnBackPress)
        assertTrue(properties.dismissOnClickOutside)
        assertTrue(properties.usePlatformDefaultWidth)
        assertTrue(properties.decorFitsSystemWindows)
        assertEquals(SecureFlagPolicy.Inherit, properties.securePolicy)
    }

    @Test
    fun `overlay type does not change dialogs in a separate Activity composition`() {
        readProperties { content ->
            CompositionLocalProvider(
                LocalAdvancedEditorDialogWindowType provides OverlayManager.OVERLAY_WINDOW_TYPE,
            ) { content() }
        }

        val activityProperties = readProperties { content -> content() }

        assertEquals(WindowManager.LayoutParams.TYPE_APPLICATION, activityProperties.windowType)
    }

    private fun readProperties(
        host: @Composable (@Composable () -> Unit) -> Unit,
    ): DialogProperties {
        val recomposer = Recomposer(EmptyCoroutineContext)
        val composition = Composition(NoOpApplier(), recomposer)
        var properties: DialogProperties? = null
        try {
            composition.setContent {
                host { properties = advancedEditorDialogProperties() }
            }
            return checkNotNull(properties)
        } finally {
            composition.dispose()
            recomposer.cancel()
        }
    }

    @Composable
    private fun NestedContent(content: @Composable () -> Unit) = content()

    private class NoOpApplier : AbstractApplier<Unit>(Unit) {
        override fun insertTopDown(index: Int, instance: Unit) = Unit
        override fun insertBottomUp(index: Int, instance: Unit) = Unit
        override fun remove(index: Int, count: Int) = Unit
        override fun move(from: Int, to: Int, count: Int) = Unit
        override fun onClear() = Unit
    }
}
