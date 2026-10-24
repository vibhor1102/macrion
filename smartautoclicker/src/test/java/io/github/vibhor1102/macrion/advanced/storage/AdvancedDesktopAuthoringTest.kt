/* Copyright (C) 2026 Vibhor Goel. SPDX-License-Identifier: GPL-3.0-or-later */
package io.github.vibhor1102.macrion.advanced.storage

import android.app.Application
import io.github.vibhor1102.macrion.advanced.source.*
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class AdvancedDesktopAuthoringTest {
    @get:Rule val temporary = TemporaryFolder()
    private val strokes = """[{"path":{"nodes":[{"position":{"x":10,"y":20}}]},"duration":0.08,"start":0}]"""

    @Test fun `gesture resources persist through package and fixed run snapshots`() {
        val store = AdvancedMacroStore(temporary.newFolder())
        val geometry = AdvancedGestureGeometry(100, 200)
        val (draft, gesture) = AdvancedMacroDraft("Macro", "macro.gesture('reward_1')").withRecordedGesture(strokes, "Reward", geometry)
        assertEquals(AdvancedReferenceLayout(100, 200), draft.referenceLayout)
        val original = store.create(draft)
        val frozen = store.snapshot(original.id)
        val changed = draft.copy(gestures = listOf(gesture.copy(name = "Changed", strokes = strokes.replace("10", "30"))))
        store.saveFromComputer(original.id, changed, 1)
        assertEquals(gesture, frozen.draft.gestures.single())
        assertEquals("Changed", store.load(original.id).draft.gestures.single().name)
        val wire = AdvancedDesktopDocument.encode(original)
        assertEquals(draft.source, AdvancedDesktopDocument.decode(wire).source)
        assertEquals(listOf(gesture), AdvancedDesktopDocument.decode(wire).gestures)
        val archive = java.io.ByteArrayOutputStream().also { store.exportPackage(original.id, it) }.toByteArray()
        val imported = store.importPackage(java.io.ByteArrayInputStream(archive))
        assertEquals(changed.gestures, imported.draft.gestures)
        val duplicate = store.duplicate(original.id, "Copy")
        assertEquals(changed.gestures, duplicate.draft.gestures)
        assertEquals(geometry, imported.draft.gestures.single().geometry)
        assertEquals(geometry, frozen.draft.gestures.single().geometry)
    }
    @Test fun `phone transactions block remote writes and releasing all editors permits sync`() {
        val root = temporary.newFolder()
        val phone = AdvancedMacroStore(root)
        val computer = AdvancedMacroStore(root)
        val created = phone.create(AdvancedMacroDraft("Macro", "# café 🌿\r\npass\r\n"))
        val one = phone.acquireEditor(created.id)
        val two = phone.acquireEditor(created.id)
        assertThrows(AdvancedMacroEditorOpenException::class.java) { computer.saveFromComputer(created.id, created.draft, 1) }
        one.close(); one.close()
        assertThrows(AdvancedMacroEditorOpenException::class.java) { computer.saveFromComputer(created.id, created.draft, 1) }
        two.close()
        val saved = computer.saveFromComputer(created.id, created.draft, 1)
        assertEquals(created.draft.source, saved.draft.source)
        assertThrows(AdvancedMacroRevisionConflictException::class.java) { computer.saveFromComputer(created.id, created.draft, 1) }
    }
    @Test fun `wire edits retain chosen values and reject missing or unsafe assets`() {
        val store = AdvancedMacroStore(temporary.newFolder())
        val setting = AdvancedSettingDeclaration("enabled", "Enabled", AdvancedSettingValue.BooleanValue(true))
        val draft = AdvancedMacroDraft("Macro", "pass", settings = listOf(setting),
            imageTargets = listOf(AdvancedImageTarget("ready", "Ready", byteArrayOf(1, 2, 3))))
        val created = store.create(draft, mapOf("enabled" to AdvancedSettingValue.BooleanValue(false)))
        val wire = AdvancedDesktopDocument.encode(created)
        val saved = store.saveFromComputer(created.id, AdvancedDesktopDocument.decode(wire), 1)
        assertEquals(AdvancedSettingValue.BooleanValue(false), saved.settingValues()["enabled"])
        assertArrayEquals(byteArrayOf(1, 2, 3), saved.draft.imageTargets.single().encodedImage)
        wire.put("images", JSONObject())
        assertThrows(Exception::class.java) { AdvancedDesktopDocument.decode(wire) }
        wire.getJSONObject("resources").getJSONArray("imageTargets").getJSONObject(0).put("id", "../outside")
        assertThrows(Exception::class.java) { AdvancedDesktopDocument.decode(wire) }
    }
    @Test fun `inline extraction preserves surrounding Unicode comments and only recognized calls`() {
        val call = "macro.gesture($strokes)"
        val source = "# 🌿\n$call  # named later\n"
        val span = PythonSourceSpan(source.indexOf(call), source.indexOf(call) + call.length)
        val statement = PythonSourceStatement("root/0", "action", "Gesture", span, emptyList(), emptyList(),
            gesture = PythonSourceGesture(strokes, span), name = "Reward")
        val analysis = PythonSourceAnalysis(source, "revision", true, emptyList(), listOf(statement))
        val extracted = AdvancedMacroDraft("Macro", source).extractGestureResources(analysis)
        assertEquals("# 🌿\nmacro.gesture(\"reward_1\")  # named later\n", extracted.source)
        assertEquals(strokes, extracted.gestures.single().strokes)
        assertEquals(source, AdvancedMacroDraft("Macro", source).extractGestureResources(analysis.copy(valid = false)).source)
    }
    @Test fun `invalid resource timing and unmatched curve controls are rejected`() {
        assertThrows(IllegalArgumentException::class.java) { validateAdvancedGesture(AdvancedGestureResource("recorded", "Gesture", strokes.replace("0.08", "61"))) }
        val twoNodes = """[{"path":{"nodes":[{"position":{"x":10,"y":20},"controlOut":{"x":20,"y":20}},{"position":{"x":30,"y":20}}]},"duration":1,"start":0}]"""
        assertThrows(IllegalArgumentException::class.java) { validateAdvancedGesture(AdvancedGestureResource("recorded", "Gesture", twoNodes)) }
    }

    @Test fun `legacy gesture metadata stays actual while malformed references are rejected`() {
        val draft = AdvancedMacroDraft("Macro", "pass\n", gestures = listOf(AdvancedGestureResource("old", "Old", strokes)))
        assertNull(AdvancedMacroFormat.decodeGestures(AdvancedMacroFormat.encodeDraftMetadata(draft)).single().geometry)
        assertNull(draft.effectiveReferenceLayout())
        for ((key, value) in listOf("frameWidth" to 0, "frameHeight" to -1, "frameWidth" to "100",
            "frameWidth" to true, "frameHeight" to 1.5, "frameWidth" to (Int.MAX_VALUE.toLong() + 1), "extra" to 1)) {
            val encoded = AdvancedMacroFormat.encodeDraftMetadata(draft)
            encoded.getJSONArray("gestures").getJSONObject(0).put("geometry",
                JSONObject().put("frameWidth", 100).put("frameHeight", 200).put(key, value))
            assertThrows(RuntimeException::class.java) { AdvancedMacroFormat.decodeGestures(encoded) }
        }
        assertThrows(IllegalArgumentException::class.java) {
            validateAdvancedGesture(draft.gestures.single().copy(geometry = AdvancedGestureGeometry(10, 200)))
        }
    }

    @Test fun `recording uses its own display without replacing an established macro reference`() {
        val existing = AdvancedReferenceLayout(200, 100, anchor = "right")
        val (draft, resource) = AdvancedMacroDraft("Macro", "pass\n", referenceLayout = existing)
            .withRecordedGesture(strokes, geometry = AdvancedGestureGeometry(400, 200))
        assertEquals(existing, draft.referenceLayout)
        assertEquals(AdvancedGestureGeometry(400, 200), resource.geometry)
        assertEquals(AdvancedReferenceLayout(400, 200), draft.copy(referenceLayout = null).effectiveReferenceLayout())
    }
}
