/* Copyright (C) 2026 Vibhor Goel. SPDX-License-Identifier: GPL-3.0-or-later */
package io.github.vibhor1102.macrion.advanced.overlay

import android.app.Application
import io.github.vibhor1102.macrion.advanced.storage.AdvancedSettingValue
import io.github.vibhor1102.macrion.core.common.overlays.R as OverlaysR
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** The overlay base debounces clicks across all controls; these controls must bypass that shared guard. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class AdvancedOverlayProofMenuTest {
    private val menu = AdvancedOverlayProofMenu(
        state = MutableStateFlow(OverlayMacroProofState()),
        onPlay = {},
        onStop = {},
        onSettingsUpdated = { _: Map<String, AdvancedSettingValue> -> },
        onClose = {},
    )

    @Test
    fun `Play Stop and Close bypass shared debounce`() {
        assertFalse(shouldDebounce(runButtonId()))
        assertFalse(shouldDebounce(closeButtonId()))
    }

    @Test
    fun `Settings and Move keep normal shared debounce`() {
        assertTrue(shouldDebounce(settingsButtonId()))
        assertTrue(shouldDebounce(OverlaysR.id.btn_move))
    }

    private fun shouldDebounce(viewId: Int): Boolean {
        val method = menu.javaClass.getDeclaredMethod("shouldDebounceMenuItemClick", Int::class.javaPrimitiveType)
            .apply { isAccessible = true }
        return method.invoke(menu, viewId) as Boolean
    }

    private fun runButtonId(): Int = field("runButtonId")
    private fun settingsButtonId(): Int = field("settingsButtonId")
    private fun closeButtonId(): Int = field("closeButtonId")

    private fun field(name: String): Int = menu.javaClass.getDeclaredField(name).run {
        isAccessible = true
        getInt(menu)
    }
}
