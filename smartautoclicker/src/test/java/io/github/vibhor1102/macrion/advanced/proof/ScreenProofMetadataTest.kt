/* Copyright (C) 2026 Vibhor Goel. SPDX-License-Identifier: GPL-3.0-or-later */
package io.github.vibhor1102.macrion.advanced.proof

import android.app.Application
import io.github.vibhor1102.macrion.advanced.storage.AdvancedColorTarget
import io.github.vibhor1102.macrion.advanced.storage.AdvancedImageTarget
import io.github.vibhor1102.macrion.advanced.storage.AdvancedMacroDocument
import io.github.vibhor1102.macrion.advanced.storage.AdvancedMacroDraft
import io.github.vibhor1102.macrion.advanced.storage.AdvancedScreenRect
import io.github.vibhor1102.macrion.advanced.storage.AdvancedSettingDeclaration
import io.github.vibhor1102.macrion.advanced.storage.AdvancedSettingValue
import io.github.vibhor1102.macrion.advanced.storage.AdvancedTextTarget
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class ScreenProofMetadataTest {
    @Test
    fun `worker receives all three owned target types and defaults without freezing live setting values`() {
        val document = AdvancedMacroDocument("macro", 7, AdvancedMacroDraft(
            name = "Macro", source = "source",
            imageTargets = listOf(AdvancedImageTarget("image", "Image", byteArrayOf(1))),
            colorTargets = listOf(AdvancedColorTarget("color", "Color", 0x010203, 100, 200, AdvancedScreenRect(2, 4, 6, 8))),
            textTargets = listOf(AdvancedTextTarget("text", "Text", "Ready", 100, 200)),
            settings = listOf(AdvancedSettingDeclaration("enabled", "Enabled", AdvancedSettingValue.BooleanValue(false))),
        ), chosenValues = mapOf("enabled" to AdvancedSettingValue.BooleanValue(true)))
        val metadata = JSONObject(document.screenProofWorkerMetadataJson())
        val targetIds = metadata.getJSONArray("targets")
        assertEquals(listOf("image", "color", "text"), (0 until targetIds.length()).map(targetIds::getString))
        assertFalse(metadata.getJSONObject("settings").getBoolean("enabled"))
        assertFalse(metadata.has("chosenValues"))
        assertEquals(7L, metadata.getLong("revision"))
    }
}
