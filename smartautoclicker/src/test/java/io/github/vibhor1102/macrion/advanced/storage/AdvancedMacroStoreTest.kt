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
    fun `captured geometry stays fixed in old Play snapshots and independent owned copies`() {
        val geometry = AdvancedImageGeometry(100, 80, AdvancedScreenRect(10, 20, 30, 40),
            AdvancedScreenRect(0, 0, 90, 70))
        val created = store.create(draft().copy(imageTargets = listOf(
            draft().imageTargets.single().copy(geometry = geometry),
        )))
        val oldRun = store.snapshot(created.id)
        val duplicate = store.duplicate(created.id, "Independent captured copy")
        val replacementGeometry = geometry.copy(captureArea = AdvancedScreenRect(40, 40, 60, 60), searchArea = null)
        val bytes = byteArrayOf(8, 9)
        val targets = putAdvancedCapturedImageTarget(created.draft.imageTargets, "ready", "Recaptured", bytes,
            replacementGeometry, 13)
        val source = "# unfinished draft\r\nif("
        store.save(created.id, created.draft.copy(source = source, imageTargets = targets), 1)
        bytes.fill(0)
        targets.single().encodedImage.fill(0)

        val nextRun = AdvancedMacroStore(root).snapshot(created.id)
        assertEquals(source, nextRun.draft.source)
        assertEquals(replacementGeometry, nextRun.draft.imageTargets.single().geometry)
        assertEquals(13, nextRun.draft.imageTargets.single().threshold)
        assertArrayEquals(byteArrayOf(8, 9), nextRun.draft.imageTargets.single().encodedImage)
        assertEquals(geometry, oldRun.draft.imageTargets.single().geometry)
        assertArrayEquals(byteArrayOf(1, 2, 3), oldRun.draft.imageTargets.single().encodedImage)
        val reopenedCopy = AdvancedMacroStore(root).load(duplicate.id)
        assertEquals(geometry, reopenedCopy.draft.imageTargets.single().geometry)
        assertArrayEquals(byteArrayOf(1, 2, 3), reopenedCopy.draft.imageTargets.single().encodedImage)
        assertEquals(1L, reopenedCopy.revision)
    }

    @Test
    fun `color edits retain source assets and live choices while old Play and duplicates stay fixed`() {
        val target = colorTarget()
        val inputTargets = mutableListOf(target)
        val created = store.create(draft().copy(colorTargets = inputTargets), mapOf("enabled" to bool(false)))
        inputTargets.clear()
        val oldRun = store.snapshot(created.id)
        val duplicate = store.duplicate(created.id, "Independent colors")
        assertEquals(listOf(target), AdvancedMacroStore(root).load(created.id).draft.colorTargets)
        AdvancedMacroStore(root).updateChosenValues(created.id, mapOf("enabled" to bool(true)))

        val changed = target.copy(name = "Recovery color", rgb = 0x102030, threshold = 17,
            area = AdvancedScreenRect(40, 40, 60, 60))
        val source = "# preserved draft café 🍃\r\nif unfinished(\n"
        val saved = store.save(created.id, created.draft.copy(source = source,
            colorTargets = putAdvancedColorTarget(created.draft.colorTargets, changed)), 1)
        val nextRun = AdvancedMacroStore(root).snapshot(created.id)

        assertEquals(2L, nextRun.revision)
        assertEquals(source, nextRun.draft.source)
        assertEquals(listOf(changed), nextRun.draft.colorTargets)
        assertEquals(created.draft.settings, nextRun.draft.settings)
        assertArrayEquals(byteArrayOf(1, 2, 3), nextRun.draft.imageTargets.single().encodedImage)
        assertEquals(mapOf("enabled" to bool(true)), saved.chosenValues)
        assertEquals(saved.chosenValues, nextRun.chosenValues)
        assertEquals(listOf(target), oldRun.draft.colorTargets)
        assertEquals(bool(false), oldRun.settingValues()["enabled"])
        assertEquals(bool(true), store.readSetting(created.id, oldRun.draft.settings.single()))
        val reopenedCopy = AdvancedMacroStore(root).load(duplicate.id)
        assertNotEquals(created.id, duplicate.id)
        assertEquals(listOf(target), reopenedCopy.draft.colorTargets)
        assertEquals(bool(false), reopenedCopy.chosenValues["enabled"])

        assertThrows(AdvancedMacroRevisionConflictException::class.java) {
            store.save(created.id, created.draft.copy(colorTargets = emptyList()), 1)
        }
        assertEquals(listOf(changed), store.load(created.id).draft.colorTargets)
        assertEquals(source, store.load(created.id).draft.source)
    }

    @Test
    fun `absent stored colors are legacy empty but explicit malformed color metadata is refused`() {
        val created = store.create(draft().copy(colorTargets = listOf(colorTarget())))
        val manifestFile = File(root, "${created.id}/revision-1/manifest.json")
        val original = JSONObject(manifestFile.readText())
        val legacy = JSONObject(original.toString()).apply { remove("colorTargets") }
        manifestFile.writeText(legacy.toString())
        assertTrue(store.load(created.id).draft.colorTargets.isEmpty())

        for (value in listOf(JSONObject.NULL, "colors", JSONObject(), 1)) {
            manifestFile.writeText(JSONObject(original.toString()).put("colorTargets", value).toString())
            assertThrows("colorTargets $value", AdvancedMacroStorageException::class.java) { store.load(created.id) }
        }
        val withoutThreshold = JSONObject(original.toString())
        withoutThreshold.getJSONArray("colorTargets").getJSONObject(0).remove("threshold")
        manifestFile.writeText(withoutThreshold.toString())
        assertEquals(5, store.load(created.id).draft.colorTargets.single().threshold)
        for (value in listOf("5", 5.5, true, JSONObject.NULL, 0, 21, Long.MAX_VALUE)) {
            val malformed = JSONObject(original.toString())
            malformed.getJSONArray("colorTargets").getJSONObject(0).put("threshold", value)
            manifestFile.writeText(malformed.toString())
            assertThrows("color threshold $value", AdvancedMacroStorageException::class.java) { store.load(created.id) }
        }
        manifestFile.writeText(original.toString())
        assertEquals(listOf(colorTarget()), store.load(created.id).draft.colorTargets)
    }

    @Test
    fun `all image and color targets share one key namespace and target limit`() {
        val base = draft().copy(colorTargets = List(63) { colorTarget("color_$it") })
        val created = store.create(base)
        assertEquals(63, store.load(created.id).draft.colorTargets.size)
        for (invalid in listOf(
            base.copy(colorTargets = base.colorTargets + colorTarget("extra")),
            draft().copy(colorTargets = listOf(colorTarget("ready"))),
            draft().copy(colorTargets = listOf(colorTarget(), colorTarget())),
        )) {
            assertThrows(AdvancedMacroStorageException::class.java) { store.save(created.id, invalid, 1) }
        }
        assertEquals(1L, store.load(created.id).revision)
        assertEquals(base.colorTargets, store.load(created.id).draft.colorTargets)
        assertEquals(listOf(AdvancedMacroSummary(created.id, "Battle", 1)), store.list())
    }

    @Test
    fun `stored geometry rejects malformed metadata instead of reverting to legacy target behavior`() {
        val created = store.create(draft())
        val manifestFile = File(root, "${created.id}/revision-1/manifest.json")
        val legacyManifest = JSONObject(manifestFile.readText())
        assertEquals(null, store.load(created.id).draft.imageTargets.single().geometry)
        val metadata = JSONObject().put("frameWidth", 100).put("frameHeight", 80)
            .put("captureArea", JSONObject().put("left", 10).put("top", 20).put("right", 30).put("bottom", 40))
        for (invalid in listOf(JSONObject.NULL, "geometry", metadata.apply { put("frameWidth", 0) })) {
            val malformed = JSONObject(legacyManifest.toString())
            malformed.getJSONArray("imageTargets").getJSONObject(0).put("geometry", invalid)
            manifestFile.writeText(malformed.toString())
            assertThrows(AdvancedMacroStorageException::class.java) { store.load(created.id) }
        }
        manifestFile.writeText(legacyManifest.toString())
        assertEquals(1L, store.load(created.id).revision)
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
    fun `saving edited declarations with a dirty Python draft preserves latest live choices and owned assets`() {
        val created = store.create(draft(), mapOf("enabled" to bool(false)))
        val staleEditorDocument = store.load(created.id)
        val oldRun = store.snapshot(created.id)
        // The overlay changes a choice after the editor loads, without advancing the authored revision.
        AdvancedMacroStore(root).updateChosenValues(created.id, mapOf("enabled" to bool(true)))
        val source = "# edited café 🍃\r\nif unfinished(\n    # keep my draft exactly\r\n"
        val declarations = listOf(
            staleEditorDocument.draft.settings.single().copy(name = "Collect rewards", defaultValue = bool(false)),
            AdvancedSettingDeclaration("message", "Report message", AdvancedSettingValue.TextValue("  New\n🍃")),
        )

        val saved = store.save(
            created.id,
            staleEditorDocument.draft.copy(source = source, settings = declarations),
            staleEditorDocument.revision,
        )
        val nextRun = AdvancedMacroStore(root).snapshot(created.id)

        assertEquals(2L, saved.revision)
        assertEquals(source, nextRun.draft.source)
        assertEquals(declarations, nextRun.draft.settings)
        assertArrayEquals(byteArrayOf(1, 2, 3), nextRun.draft.imageTargets.single().encodedImage)
        assertEquals("ready", nextRun.draft.imageTargets.single().id)
        assertEquals("Ready", nextRun.draft.imageTargets.single().name)
        assertEquals(mapOf("enabled" to bool(true)), nextRun.chosenValues)
        assertEquals(bool(true), nextRun.settingValues()["enabled"])
        assertEquals(AdvancedSettingValue.TextValue("  New\n🍃"), nextRun.settingValues()["message"])
        assertEquals(nextRun.chosenValues, saved.chosenValues)

        assertEquals(1L, oldRun.revision)
        assertEquals("old program", oldRun.draft.source)
        assertEquals("Enabled", oldRun.draft.settings.single().name)
        assertEquals(bool(true), oldRun.draft.settings.single().defaultValue)
        assertEquals(bool(false), oldRun.settingValues()["enabled"])
        assertEquals(bool(true), store.readSetting(created.id, oldRun.draft.settings.single()))
    }

    @Test
    fun `declaration type changes and removal retain dormant choices for a matching declaration later`() {
        val created = store.create(draft(), mapOf("enabled" to bool(false)))
        val originalRun = store.snapshot(created.id)
        val countDeclaration = AdvancedSettingDeclaration("enabled", "Battle count", AdvancedSettingValue.IntegerValue(10))
        val changed = store.save(created.id, created.draft.copy(settings = listOf(countDeclaration)), 1)
        val countRun = store.snapshot(created.id)

        assertEquals(mapOf("enabled" to bool(false)), changed.chosenValues)
        assertEquals(AdvancedSettingValue.IntegerValue(10), countRun.settingValues()["enabled"])
        assertEquals(bool(false), store.readSetting(created.id, originalRun.draft.settings.single()))
        assertEquals(AdvancedSettingValue.IntegerValue(10), store.readSetting(created.id, countDeclaration))

        val removed = store.save(created.id, changed.draft.copy(settings = emptyList()), 2)
        assertEquals(mapOf("enabled" to bool(false)), removed.chosenValues)
        assertTrue(removed.settingValues().isEmpty())
        assertEquals(bool(false), store.readSetting(created.id, originalRun.draft.settings.single()))
        assertEquals(AdvancedSettingValue.IntegerValue(10), store.readSetting(created.id, countDeclaration))

        val restoredDeclaration = AdvancedSettingDeclaration("enabled", "Collect rewards again", bool(true))
        store.save(created.id, removed.draft.copy(settings = listOf(restoredDeclaration)), 3)
        val restored = AdvancedMacroStore(root).snapshot(created.id)
        assertEquals(4L, restored.revision)
        assertEquals(mapOf("enabled" to bool(false)), restored.chosenValues)
        assertEquals(bool(false), restored.settingValues()["enabled"])
        assertEquals(bool(false), store.readSetting(created.id, restoredDeclaration))
        assertEquals(AdvancedSettingValue.IntegerValue(10), countRun.settingValues()["enabled"])
        assertEquals(listOf(countDeclaration), countRun.draft.settings)
        assertArrayEquals(byteArrayOf(1, 2, 3), restored.draft.imageTargets.single().encodedImage)
    }

    @Test
    fun `a retained overlay can update its declarations after authored removal or type change`() {
        val count = AdvancedSettingDeclaration("count", "Count", AdvancedSettingValue.IntegerValue(1))
        val created = store.create(draft().copy(settings = draft().settings + count))
        val retainedDeclarations = created.draft.settings
        val changedType = AdvancedSettingDeclaration("enabled", "Retry count", AdvancedSettingValue.IntegerValue(7))
        store.save(created.id, created.draft.copy(settings = listOf(changedType, count)), 1)
        store.updateChosenValues(created.id, mapOf("count" to AdvancedSettingValue.IntegerValue(9)))

        // This overlay still owns the earlier toggle declaration, not the edited integer.
        store.updateChosenValues(created.id, mapOf("enabled" to bool(false)), retainedDeclarations)
        val edited = store.snapshot(created.id)
        assertEquals(2L, edited.revision)
        assertEquals(bool(false), store.readSetting(created.id, retainedDeclarations.first()))
        assertEquals(AdvancedSettingValue.IntegerValue(7), edited.settingValues()["enabled"])
        assertEquals(AdvancedSettingValue.IntegerValue(9), edited.settingValues()["count"])
        assertThrows(AdvancedMacroStorageException::class.java) {
            store.updateChosenValues(created.id, mapOf("enabled" to bool(true)))
        }
        assertThrows(AdvancedMacroStorageException::class.java) {
            store.updateChosenValues(created.id, mapOf("enabled" to AdvancedSettingValue.IntegerValue(2)), retainedDeclarations)
        }

        store.save(created.id, edited.draft.copy(settings = listOf(count)), 2)
        store.updateChosenValues(created.id, mapOf("enabled" to bool(true)), retainedDeclarations)
        val removed = store.snapshot(created.id)
        assertEquals(3L, removed.revision)
        assertEquals(listOf(count), removed.draft.settings)
        assertEquals(bool(true), store.readSetting(created.id, retainedDeclarations.first()))
        assertEquals(bool(true), removed.chosenValues["enabled"])
        assertEquals(AdvancedSettingValue.IntegerValue(9), removed.chosenValues["count"])
        assertThrows(AdvancedMacroStorageException::class.java) {
            store.updateChosenValues(created.id, mapOf("missing" to bool(false)), retainedDeclarations)
        }
        assertThrows(AdvancedMacroStorageException::class.java) {
            store.updateChosenValues(created.id, mapOf("enabled" to bool(false)), retainedDeclarations + retainedDeclarations.first())
        }
        assertEquals(removed.chosenValues, store.load(created.id).chosenValues)
    }

    @Test
    fun `image name and threshold edits persist for next Play while old run and duplicate remain fixed`() {
        val created = store.create(draft(), mapOf("enabled" to bool(false)))
        val oldRun = store.snapshot(created.id)
        val copy = store.duplicate(created.id, "Independent copy")
        val targets = updateAdvancedImageTarget(created.draft.imageTargets, "ready", "Start button", "14")
        val dirtySource = "# retained draft\r\nif unfinished(\n"
        val saved = store.save(created.id, created.draft.copy(source = dirtySource, imageTargets = targets), 1)
        val nextRun = AdvancedMacroStore(root).snapshot(created.id)

        assertEquals(2L, nextRun.revision)
        assertEquals(dirtySource, nextRun.draft.source)
        assertEquals("ready", nextRun.draft.imageTargets.single().id)
        assertEquals("Start button", nextRun.draft.imageTargets.single().name)
        assertEquals(14, nextRun.draft.imageTargets.single().threshold)
        assertArrayEquals(byteArrayOf(1, 2, 3), nextRun.draft.imageTargets.single().encodedImage)
        assertEquals(created.draft.settings, nextRun.draft.settings)
        assertEquals(created.chosenValues, saved.chosenValues)
        assertEquals("Ready", oldRun.draft.imageTargets.single().name)
        assertEquals(5, oldRun.draft.imageTargets.single().threshold)
        val reopenedCopy = store.load(copy.id)
        assertEquals("Ready", reopenedCopy.draft.imageTargets.single().name)
        assertEquals(5, reopenedCopy.draft.imageTargets.single().threshold)
        assertArrayEquals(byteArrayOf(1, 2, 3), reopenedCopy.draft.imageTargets.single().encodedImage)
    }

    @Test
    fun `legacy stored targets use default threshold and malformed metadata is rejected`() {
        val custom = draft().copy(imageTargets = listOf(draft().imageTargets.single().copy(threshold = 17)))
        val created = store.create(custom)
        val manifestFile = File(root, "${created.id}/revision-1/manifest.json")
        val manifest = JSONObject(manifestFile.readText())
        assertEquals(17, manifest.getJSONArray("imageTargets").getJSONObject(0).getInt("threshold"))
        manifest.getJSONArray("imageTargets").getJSONObject(0).remove("threshold")
        manifestFile.writeText(manifest.toString())
        assertEquals(5, AdvancedMacroStore(root).snapshot(created.id).draft.imageTargets.single().threshold)
        assertEquals(17, created.draft.imageTargets.single().threshold)

        for (value in listOf("5", 5.5, true, JSONObject.NULL, 0, 21, Long.MAX_VALUE)) {
            val malformed = JSONObject(manifest.toString())
            malformed.getJSONArray("imageTargets").getJSONObject(0).put("threshold", value)
            manifestFile.writeText(malformed.toString())
            assertThrows(AdvancedMacroStorageException::class.java) { store.load(created.id) }
        }
        manifestFile.writeText(manifest.toString())
        assertEquals(5, store.load(created.id).draft.imageTargets.single().threshold)
    }

    @Test
    fun `out of range authored image thresholds are refused before publishing`() {
        for (threshold in listOf(0, 21)) {
            assertThrows(AdvancedMacroStorageException::class.java) {
                store.create(draft().copy(imageTargets = listOf(draft().imageTargets.single().copy(threshold = threshold))))
            }
        }
        assertTrue(store.list().isEmpty())
        val created = store.create(draft())
        assertEquals(5, created.draft.imageTargets.single().threshold)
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

    private fun colorTarget(id: String = "status_color") = AdvancedColorTarget(id, "Status color", 0xAABBCC,
        100, 80, AdvancedScreenRect(10, 20, 30, 40))
}
