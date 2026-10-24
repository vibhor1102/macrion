/* Copyright (C) 2026 Vibhor Goel. SPDX-License-Identifier: GPL-3.0-or-later */
package io.github.vibhor1102.macrion.advanced.storage

import android.app.Application
import io.github.vibhor1102.macrion.advanced.proof.screenProofWorkerMetadataJson
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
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
class AdvancedReferenceLayoutTest {
    @get:Rule val temporaryFolder = TemporaryFolder()

    @Test fun `reference defaults survive store copies packages and desktop documents`() {
        val root = temporaryFolder.newFolder()
        val store = AdvancedMacroStore(root)
        val reference = AdvancedReferenceLayout(1920, 1080, "fit", "bottom_right")
        val original = store.create(AdvancedMacroDraft("Portable", "pass\n", referenceLayout = reference))
        assertEquals(reference, AdvancedMacroStore(root).load(original.id).draft.referenceLayout)
        assertEquals(reference, store.duplicate(original.id, "Copy").draft.referenceLayout)
        val bytes = ByteArrayOutputStream().also { store.exportPackage(original.id, it) }.toByteArray()
        assertEquals(reference, store.importPackage(ByteArrayInputStream(bytes)).draft.referenceLayout)
        assertEquals(reference, AdvancedDesktopDocument.decode(AdvancedDesktopDocument.encode(original)).referenceLayout)
        val snapshot = store.snapshot(original.id)
        store.save(original.id, original.draft.copy(referenceLayout = reference.copy(policy = "shorter_edge")), original.revision)
        assertEquals(reference, snapshot.draft.referenceLayout)
        val metadata = JSONObject(snapshot.screenProofWorkerMetadataJson()).getJSONObject("referenceLayout")
        assertEquals(1920, metadata.getInt("width"))
        assertEquals("fit", metadata.getString("policy"))
        assertEquals("bottom_right", metadata.getString("anchor"))
    }

    @Test fun `first capture establishes the reference and later captures do not replace it`() {
        val first = AdvancedMacroDraft("Portable", "pass\n").withReferenceDisplay(1920, 1080)
        assertEquals(AdvancedReferenceLayout(1920, 1080), first.referenceLayout)
        assertEquals(first, first.withReferenceDisplay(2400, 1080))
        val existing = AdvancedMacroDraft("Old", "pass\n", imageTargets = listOf(AdvancedImageTarget("button", "Button",
            byteArrayOf(1), geometry = AdvancedImageGeometry(1280, 720, AdvancedScreenRect(0, 0, 20, 20)))))
        assertEquals(AdvancedReferenceLayout(1280, 720), existing.withReferenceDisplay(1920, 1080).referenceLayout)
        assertEquals(1280, JSONObject(AdvancedMacroDocument("old", 1, existing, emptyMap())
            .screenProofWorkerMetadataJson()).getJSONObject("referenceLayout").getInt("width"))
    }

    @Test fun `legacy metadata without reference stays readable and does not invent geometry`() {
        assertNull(AdvancedMacroFormat.decodeReferenceLayout(JSONObject()))
        val draft = AdvancedMacroDraft("No captures", "pass\n")
        assertNull(draft.effectiveReferenceLayout())
        assertFalse(JSONObject(AdvancedMacroDocument("macro", 1, draft, emptyMap())
            .screenProofWorkerMetadataJson()).has("referenceLayout"))
    }

    @Test fun `malformed reference values cannot be persisted or silently coerced`() {
        val valid = AdvancedMacroFormat.encodeReferenceLayout(AdvancedReferenceLayout(1920, 1080))
        for ((key, value) in listOf("width" to 0, "width" to true, "height" to "1080", "height" to 1.5,
            "policy" to "stretch", "anchor" to "middle", "extra" to 1)) {
            val bad = JSONObject(valid.toString()).put(key, value)
            assertThrows(RuntimeException::class.java) {
                AdvancedMacroFormat.decodeReferenceLayout(JSONObject().put("referenceLayout", bad))
            }
        }
        assertThrows(RuntimeException::class.java) {
            AdvancedMacroFormat.decodeReferenceLayout(JSONObject().put("referenceLayout", JSONObject.NULL))
        }
        val store = AdvancedMacroStore(temporaryFolder.newFolder())
        assertThrows(AdvancedMacroStorageException::class.java) {
            store.create(AdvancedMacroDraft("Bad", "pass\n", referenceLayout = AdvancedReferenceLayout(0, 1080)))
        }
    }
}
