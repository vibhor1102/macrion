/*
 * Copyright (C) 2026 Vibhor Goel
 * SPDX-License-Identifier: GPL-3.0-or-later
 */
package io.github.vibhor1102.macrion.advanced.storage

import android.app.Application
import androidx.core.util.AtomicFile
import java.io.File
import java.io.IOException
import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class AdvancedMacroStoreTest {
    @get:Rule
    val temporaryFolder = TemporaryFolder()

    private lateinit var root: File
    private lateinit var store: AdvancedMacroStore

    @Before
    fun setUp() {
        root = temporaryFolder.newFolder("advanced-macros")
        store = AdvancedMacroStore(root)
    }

    @Test
    fun `invalid Python drafts survive a fresh store without normalization or loss of owned bytes`() {
        val source = "# untouched café 🍃\r\n\r\nif unfinished(\n    # draft\r\n"
        val bytes = byteArrayOf(9, 8, 7, 6)
        val created = store.create(draft(source = source, bytes = bytes), mapOf("enabled" to bool(false)))
        bytes.fill(0)

        val reopened = AdvancedMacroStore(root).load(created.id)
        assertEquals(created.id, reopened.id)
        assertEquals(1L, reopened.revision)
        assertEquals(source, reopened.draft.source)
        assertArrayEquals(byteArrayOf(9, 8, 7, 6), reopened.draft.imageTargets.single().encodedImage)
        assertEquals(bool(false), reopened.chosenValues["enabled"])
        assertEquals(bool(true), reopened.draft.settings.single().defaultValue)
        assertEquals(listOf(AdvancedMacroSummary(created.id, "Battle", 1)), store.list())
    }

    @Test
    fun `Play snapshot retains old authored content while later chosen reads observe live values`() {
        val created = store.create(draft())
        val frozen = store.snapshot(created.id)
        val oldDeclaration = frozen.draft.settings.single()

        store.save(
            created.id,
            draft(source = "new program", bytes = byteArrayOf(2, 3), default = false),
            expectedRevision = 1,
        )
        store.updateChosenValues(created.id, mapOf("enabled" to bool(false)))

        assertEquals("old program", frozen.draft.source)
        assertArrayEquals(byteArrayOf(1, 2, 3), frozen.draft.imageTargets.single().encodedImage)
        assertEquals(bool(true), frozen.settingValues()["enabled"])
        assertEquals(bool(false), store.readSetting(created.id, oldDeclaration))
        val nextPlay = store.snapshot(created.id)
        assertEquals(2L, nextPlay.revision)
        assertEquals("new program", nextPlay.draft.source)
        assertArrayEquals(byteArrayOf(2, 3), nextPlay.draft.imageTargets.single().encodedImage)
        assertEquals(bool(false), nextPlay.settingValues()["enabled"])

        // A subsequent authored type change cannot alter the old run's declaration/default.
        val integerDeclaration = AdvancedSettingDeclaration("enabled", "Count", AdvancedSettingValue.IntegerValue(4))
        store.save(created.id, nextPlay.draft.copy(settings = listOf(integerDeclaration)), 2)
        store.updateChosenValues(created.id, mapOf("enabled" to AdvancedSettingValue.IntegerValue(7)))
        assertEquals(bool(true), store.readSetting(created.id, oldDeclaration))
        assertEquals(AdvancedSettingValue.IntegerValue(7), store.readSetting(created.id, integerDeclaration))
    }

    @Test
    fun `duplicating a macro makes independently owned source assets and chosen values`() {
        val original = store.create(draft(), mapOf("enabled" to bool(false)))
        val copy = store.duplicate(original.id, "Battle copy")
        assertNotEquals(original.id, copy.id)
        assertEquals("Battle copy", copy.draft.name)
        assertEquals(bool(false), copy.chosenValues["enabled"])

        store.save(original.id, draft(source = "changed", bytes = byteArrayOf(99)), 1)
        store.updateChosenValues(original.id, mapOf("enabled" to bool(true)))
        copy.draft.imageTargets.single().encodedImage.fill(0)

        val reopenedCopy = AdvancedMacroStore(root).load(copy.id)
        assertEquals("old program", reopenedCopy.draft.source)
        assertArrayEquals(byteArrayOf(1, 2, 3), reopenedCopy.draft.imageTargets.single().encodedImage)
        assertEquals(bool(false), reopenedCopy.chosenValues["enabled"])
        assertEquals(1L, reopenedCopy.revision)
    }

    @Test
    fun `failed publication leaves the previous complete revision and permits another save`() {
        var fail = false
        val failingStore = AdvancedMacroStore(root) {
            if (fail) throw IOException("Simulated interruption before pointer publication")
        }
        val created = failingStore.create(draft(), mapOf("enabled" to bool(false)))
        fail = true
        assertThrows(AdvancedMacroStorageException::class.java) {
            failingStore.save(created.id, draft(source = "unpublished", bytes = byteArrayOf(4)), 1)
        }
        val afterFailure = store.snapshot(created.id)
        assertEquals(1L, afterFailure.revision)
        assertEquals("old program", afterFailure.draft.source)
        assertArrayEquals(byteArrayOf(1, 2, 3), afterFailure.draft.imageTargets.single().encodedImage)
        assertEquals(bool(false), afterFailure.chosenValues["enabled"])

        fail = false
        val saved = failingStore.save(created.id, draft(source = "published", bytes = byteArrayOf(5)), 1)
        assertEquals(2L, saved.revision)
        assertEquals("published", saved.draft.source)
        assertArrayEquals(byteArrayOf(5), saved.draft.imageTargets.single().encodedImage)
        assertFalse(File(root, "${created.id}/revision-1").exists())
    }

    @Test
    @Config(sdk = [24], application = Application::class)
    fun `an interrupted atomic pointer write is ignored and stale editor saves are rejected`() {
        val created = store.create(draft())
        val atomicPointer = AtomicFile(File(root, "${created.id}/current.json"))
        atomicPointer.startWrite().use { it.write("unfinished".toByteArray()) }
        val otherEditor = AdvancedMacroStore(root)
        val recovered = otherEditor.load(created.id)
        assertEquals(created.id, recovered.id)
        assertEquals(created.revision, recovered.revision)
        assertEquals(created.draft.source, recovered.draft.source)
        assertArrayEquals(created.draft.imageTargets.single().encodedImage, recovered.draft.imageTargets.single().encodedImage)
        otherEditor.save(created.id, draft(source = "newer"), 1)

        val conflict = assertThrows(AdvancedMacroRevisionConflictException::class.java) {
            store.save(created.id, draft(source = "stale"), 1)
        }
        assertEquals(1L, conflict.expected)
        assertEquals(2L, conflict.actual)
        assertEquals("newer", store.load(created.id).draft.source)
    }

    @Test
    fun `a silently failed atomic rename cannot prune the previous authored revision`() {
        val created = store.create(draft())
        val pointer = File(root, "${created.id}/current.json")
        val oldPointerBytes = pointer.readBytes()
        val interruptedStore = AdvancedMacroStore(root) {
            // AtomicFile can create .new, but its final rename cannot replace a nonempty directory.
            // finishWrite only logs this failure, so the store must verify publication itself.
            assertTrue(pointer.delete())
            assertTrue(pointer.mkdir())
            File(pointer, "obstruction").writeText("blocked")
        }
        assertThrows(AdvancedMacroStorageException::class.java) {
            interruptedStore.save(created.id, draft(source = "unpublished", bytes = byteArrayOf(7)), 1)
        }
        assertTrue(File(root, "${created.id}/revision-1/program.py").isFile)
        assertTrue(pointer.deleteRecursively())
        pointer.writeBytes(oldPointerBytes)
        val recovered = store.snapshot(created.id)
        assertEquals(1L, recovered.revision)
        assertEquals("old program", recovered.draft.source)
        assertArrayEquals(byteArrayOf(1, 2, 3), recovered.draft.imageTargets.single().encodedImage)
    }

    @Test
    fun `setting updates merge keys without changing the authored revision or defaults`() {
        val count = AdvancedSettingDeclaration("count", "Battle count", AdvancedSettingValue.IntegerValue(10))
        val created = store.create(draft().copy(settings = draft().settings + count))
        store.updateChosenValues(created.id, mapOf("enabled" to bool(false)))
        store.updateChosenValues(created.id, mapOf("count" to AdvancedSettingValue.IntegerValue(20)))
        val loaded = store.load(created.id)

        assertEquals(1L, loaded.revision)
        assertEquals(bool(false), loaded.settingValues()["enabled"])
        assertEquals(AdvancedSettingValue.IntegerValue(20), loaded.settingValues()["count"])
        assertEquals(AdvancedSettingValue.IntegerValue(10), loaded.draft.settings.last().defaultValue)
        assertThrows(AdvancedMacroStorageException::class.java) {
            store.updateChosenValues(created.id, mapOf("count" to AdvancedSettingValue.TextValue("wrong type")))
        }
        assertThrows(AdvancedMacroStorageException::class.java) {
            store.updateChosenValues(created.id, mapOf("missing" to bool(true)))
        }
        assertEquals(loaded.chosenValues, store.load(created.id).chosenValues)
    }

    @Test
    fun `all primitive setting values survive reopening while authored declarations stay fixed`() {
        val defaults = listOf(
            AdvancedSettingDeclaration("toggle", "Toggle", bool(false)),
            AdvancedSettingDeclaration("count", "Count", AdvancedSettingValue.IntegerValue(1)),
            AdvancedSettingDeclaration("delay", "Delay", AdvancedSettingValue.DecimalValue(0.5)),
            AdvancedSettingDeclaration("message", "Message", AdvancedSettingValue.TextValue("Original")),
        )
        val created = store.create(draft().copy(settings = defaults))
        val selected = mapOf(
            "toggle" to bool(true),
            "count" to AdvancedSettingValue.IntegerValue(9_007_199_254_740_993L),
            "delay" to AdvancedSettingValue.DecimalValue(0.25),
            "message" to AdvancedSettingValue.TextValue("  Updated\n🍃"),
        )
        store.updateChosenValues(created.id, selected)
        val reopenedStore = AdvancedMacroStore(root)
        val loaded = reopenedStore.snapshot(created.id)
        assertEquals(1L, loaded.revision)
        assertEquals(defaults, loaded.draft.settings)
        assertEquals(selected, loaded.settingValues())
        for (declaration in created.draft.settings) {
            assertEquals(selected[declaration.key], reopenedStore.readSetting(created.id, declaration))
        }
    }

    @Test
    fun `missing owned assets and unsupported manifests are errors rather than empty content`() {
        val missingAsset = store.create(draft())
        assertTrue(File(root, "${missingAsset.id}/revision-1/images/ready.bin").delete())
        assertThrows(AdvancedMacroStorageException::class.java) { store.snapshot(missingAsset.id) }

        val unsupported = store.create(draft())
        val manifestFile = File(root, "${unsupported.id}/revision-1/manifest.json")
        val manifest = JSONObject(manifestFile.readText()).put("formatVersion", 99)
        manifestFile.writeText(manifest.toString())
        assertThrows(AdvancedMacroStorageException::class.java) { store.load(unsupported.id) }
        assertThrows(AdvancedMacroStorageException::class.java) { store.load("../outside") }
        assertThrows(AdvancedMacroStorageException::class.java) {
            store.create(draft().copy(imageTargets = listOf(AdvancedImageTarget("../escape", "Unsafe", byteArrayOf(1)))))
        }
        assertFalse(File(root.parentFile, "outside").exists())
    }

    private fun draft(
        source: String = "old program",
        bytes: ByteArray = byteArrayOf(1, 2, 3),
        default: Boolean = true,
    ) = AdvancedMacroDraft(
        name = "Battle",
        source = source,
        imageTargets = listOf(AdvancedImageTarget("ready", "Ready", bytes)),
        settings = listOf(AdvancedSettingDeclaration("enabled", "Enabled", bool(default))),
    )

    private fun bool(value: Boolean) = AdvancedSettingValue.BooleanValue(value)
}
